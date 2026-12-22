/* arm64 Alpine/musl, from src/main:
 * gcc -std=c11 -Os -Wall -Wextra -Werror -static-pie -fPIE -fstack-protector-strong \
 *   -Wl,-z,max-page-size=65536,-z,relro,-z,now -s cpp/minis_chroot.c \
 *   -o jniLibs/arm64-v8a/libminischroot.so
 * Only this package-installed, read-only executable performs setup. No user
 * paths, command, payload, environment or app executables in privileged setup.
 */
#define _GNU_SOURCE
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <grp.h>
#include <linux/capability.h>
#include <poll.h>
#include <sched.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mount.h>
#include <sys/prctl.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <unistd.h>

#ifndef SYS_mount_setattr
#define SYS_mount_setattr 442  /* Linux 5.12; older musl cross headers lack the macro */
#endif

#define CHECK(c) do { if (!(c)) _exit(125); } while (0)
#define JOIN(b, ...) CHECK((unsigned)snprintf(b,sizeof(b),__VA_ARGS__) < sizeof(b))
#define SHELL "/system/bin/sh"
#define LOCK (MS_NOSUID | MS_NODEV | MS_NOEXEC | MS_RDONLY)
static uid_t uid;
static int private_pid;
static gid_t app_groups[2];
static int group_count;

/* Trust only groups attested by the kernel for the Android app peer.
 * Never inherit su groups or accept gids from argv, files, or environment. */
static void peer_groups(int fd) {
    gid_t ids[256]; socklen_t len=sizeof(ids);
    CHECK(!getsockopt(fd,SOL_SOCKET,SO_PEERGROUPS,ids,&len) && len<=sizeof(ids));
    gid_t everybody=(uid/100000u)*100000u + 9997u;
    for (size_t i=0; i<len/sizeof(ids[0]); i++) {
        if (ids[i]!=3003 && ids[i]!=everybody) continue;
        if (group_count && ids[i]==app_groups[group_count-1]) continue;
        CHECK(group_count<2);
        app_groups[group_count++]=ids[i];
    }
}


/* Protocol G1: no untrusted path in the su command line. Only accept a
 * length-bounded, directory-only plan for Android storage in this private
 * namespace. The command and env remain unread until AFTER drop(). */
#include <limits.h>
#include <sys/statvfs.h>
#define MAX_GUARDS 11
static int guarded;static int conservative;
static int pin_storage(const char *path) {
    if (strncmp(path,"/storage/",9) || strlen(path)>=PATH_MAX || strstr(path,"//")) return -1;
    char copy[PATH_MAX];strcpy(copy,path+9);
    char *rest=copy,*vol=strsep(&rest,"/");
    if (!*vol || !strcmp(vol,".") || !strcmp(vol,"..")) return -1;
    if (!strcmp(vol,"emulated")) {
        char user[32];snprintf(user,sizeof user,"%u",uid/100000u);
        if (!rest || strcmp(strsep(&rest,"/"),user)) return -1;
    } else if (strlen(vol)>64 || strlen(vol)<4 || vol[strspn(vol,"ABCDEFabcdef0123456789-")]) return -1;
    int fd=open("/storage",O_PATH|O_DIRECTORY|O_NOFOLLOW|O_CLOEXEC);
    if(fd<0)return -1;
    strcpy(copy,path+9);rest=copy;
    while(rest){
        char *name=strsep(&rest,"/");
        if(!*name || !strcmp(name,".") || !strcmp(name,"..")){close(fd);return -1;}
        int next=openat(fd,name,O_PATH|O_DIRECTORY|O_NOFOLLOW|O_CLOEXEC);
        close(fd);if(next<0)return -1;fd=next;
    }
    return fd;
}
static int cover_readonly(int fd) {
    /* Use immutable pinned file descriptors at both ends. Clone children too,
     * so a nested mount cannot regain write access. */
    const unsigned recurse=0x8000, empty=0x1000;
    int tree=syscall(SYS_open_tree,fd,"",empty|recurse|1u|O_CLOEXEC);
    if(tree<0)return -1;
    struct {uint64_t set,clear,prop,userns;} attr={MS_RDONLY|MS_NOSUID|MS_NODEV|MS_NOEXEC,0,0,0};
    int rc=syscall(SYS_mount_setattr,tree,"",empty|recurse,&attr,sizeof attr);
    if(!rc) rc=syscall(SYS_move_mount,tree,"",fd,"",0x04u|0x40u);
    close(tree);return rc;
}
static int hide_aliases(void) {
    /* Other FUSE mirrors must not be writable via another spelling. The
     * visible /storage and /sdcard trees are left in place. */
    static const char *const paths[]={"/mnt/user","/mnt/installer","/mnt/androidwritable","/mnt/pass_through","/mnt/runtime","/mnt/media_rw","/data/media"};
    for (size_t i=0;i<sizeof paths/sizeof *paths;i++) {
        struct stat st;
        if(lstat(paths[i],&st)) {if(errno==ENOENT) continue;return -1;}
        if(!S_ISDIR(st.st_mode) || mount("tmpfs",paths[i],"tmpfs",LOCK,"mode=000,size=4k"))return -1;
    }
    return 0;
}
static int storage_fallback(void) {
    struct {uint64_t set,clear,prop,userns;} attr={MS_RDONLY|MS_NOSUID|MS_NODEV|MS_NOEXEC,0,0,0};
    return syscall(SYS_mount_setattr,AT_FDCWD,"/storage",0x8000u,&attr,sizeof attr)==0;
}
static int protect_plan(int fd,int required) {
    unsigned char n;
    if (write(fd,"G",1)!=1 || recv(fd,&n,1,MSG_WAITALL)!=1 || n>MAX_GUARDS || (required&&!n)) return -1;
    if (!n) return 0;
    guarded=1;
    char path[PATH_MAX];size_t prev=0;
    for(unsigned i=0;i<n;i++) {
        unsigned char b[2];if(recv(fd,b,2,MSG_WAITALL)!=2)return -1;
        size_t len=((size_t)b[0]<<8)|b[1];
        if(len<10||len>=sizeof(path)||len<prev||recv(fd,path,len,MSG_WAITALL)!=(ssize_t)len||memchr(path,0,len)) return -1;
        path[len]=0;prev=len;
        int dir=pin_storage(path);if(dir<0)return -1;
        struct stat before,after;struct statvfs v;
        int ok=!fstat(dir,&before)&&!cover_readonly(dir);
        close(dir);if(!ok)return -1;
        int test=pin_storage(path);if(test<0)return -1;
        ok=!fstat(test,&after)&&before.st_dev==after.st_dev&&before.st_ino==after.st_ino&&
           !statvfs(path,&v)&&(v.f_flag&ST_RDONLY);
        close(test);if(!ok)return -1;
    }
    return hide_aliases();
}

/* Pin without following app-controlled symlinks. Only fixed subdirectories
 * below the caller's private app directory are accepted. */
static int source(const char *path) {
    char copy[512];
    struct stat user0;
    if (uid<100000 && !strncmp(path,"/data/user/0/",13) &&
        !lstat("/data/user/0",&user0) && S_ISLNK(user0.st_mode)) {
        JOIN(copy,"/data/data/%s",path+13);
    } else JOIN(copy, "%s", path);
    int fd = open("/", O_PATH|O_DIRECTORY|O_CLOEXEC);
    CHECK(fd>=0);
    char *p = copy, *name;
    while ((name = strsep(&p, "/"))) {
        if (!*name) continue;
        CHECK(strcmp(name,".") && strcmp(name,".."));
        int next = openat(fd,name,O_PATH|O_DIRECTORY|O_NOFOLLOW|O_CLOEXEC);
        CHECK(next>=0);
        struct stat st;
        CHECK(!fstat(next,&st) && (p ? (st.st_uid == uid || st.st_uid < 10000) : st.st_uid == uid));
        close(fd);
        fd = next;
    }
    return fd;
}

/* Keep the real Android root, but mask private app data (including settings
 * and databases) inside THIS mount namespace. Re-expose only pinned working
 * directories. No mutable target below an existing bind is ever resolved. */
static void prepare(const char *pkg,const char *sid,unsigned ro,int core,int local) {
    char root[256], path[512], target[64], from[64], sub[192];
    JOIN(root,"/data/user/%u/%s",uid/100000,pkg);
    int app=source(root);
    const char *const names[]={"workspace","attachments","browser","offloads","shared","memory","skills","mcp-servers","docs","host-tools","agent-runtime"};
    int fds[11];
    for (int i=0;i<11;i++) {
        fds[i]=-1;
        if ((!i && !local) || (core && i>0 && i<9)) continue;
        if (i<4) JOIN(path,"%s/files/minis-sessions/%s/%s",root,sid,names[i]);
        else if (i<9) JOIN(path,"%s/files/minis-global/%s",root,names[i]);
        else JOIN(path,"%s/%s/%s",root,i==9?"files":"no_backup",names[i]);
        fds[i]=source(path);
    }
    JOIN(target,"/proc/self/fd/%d",app);
    CHECK(!mount("tmpfs",target,"tmpfs",MS_NOSUID|MS_NODEV|MS_NOEXEC,"mode=755,size=1m"));
    close(app);
    CHECK(!chdir(root));
    struct stat st;
    CHECK(!stat(".",&st) && !st.st_uid);
    CHECK(!mkdir("files",0755) && !mkdir("no_backup",0755));
    CHECK(!mkdir("files/minis-sessions",0755) && !mkdir("files/minis-global",0755));
    JOIN(sub,"files/minis-sessions/%s",sid);
    CHECK(!mkdir(sub,0755));
    for (int i=0;i<11;i++) if (fds[i]>=0) {
        const char *dir=i<4?sub:i<9?"files/minis-global":i==9?"files":"no_backup";
        JOIN(path,"%s/%s",dir,names[i]);
        JOIN(from,"/proc/self/fd/%d",fds[i]);
        CHECK(!mkdir(path,0755));
        CHECK(!mount(from,path,NULL,MS_BIND,NULL));
        int readonly=i==8 || i==10 || (ro & (1u<<i));
        CHECK(!mount(NULL,path,NULL,MS_BIND|MS_REMOUNT|MS_NOSUID|MS_NODEV|(readonly?MS_RDONLY:0),NULL));
        close(fds[i]);
    }
    CHECK(!chdir("/"));
    if (private_pid) CHECK(!mount("proc","/proc","proc",LOCK,NULL));
    else {
        // Do not replace Android's restricted procfs with a new global proc.
        CHECK(!mount("/proc","/proc",NULL,MS_BIND,NULL));
        CHECK(!mount(NULL,"/proc",NULL,MS_REMOUNT|MS_BIND|LOCK,NULL));
    }
    CHECK(!chroot("/") && !chdir("/"));
}

/* No su groups, saved root IDs, inheritable/permitted/effective/ambient
 * capabilities or setuid transitions. Verify before reading anything. */
static void drop(void) {
    gid_t current[2];
    CHECK(!prctl(PR_SET_NO_NEW_PRIVS,1,0,0,0));
    CHECK(!prctl(PR_CAP_AMBIENT,PR_CAP_AMBIENT_CLEAR_ALL,0,0,0) || errno==EINVAL);
    for (int i=0;i<64;i++) {
        if (prctl(PR_CAPBSET_DROP,i,0,0,0)) { CHECK(errno==EINVAL); break; }
    }
    CHECK(!setgroups(group_count,app_groups));
    CHECK(!setresgid(uid,uid,uid) && !setresuid(uid,uid,uid));
    struct __user_cap_header_struct h={_LINUX_CAPABILITY_VERSION_3,0};
    struct __user_cap_data_struct d[2]={{0}};
    CHECK(!syscall(SYS_capset,&h,d) && !syscall(SYS_capget,&h,d));
    for (int i=0;i<2;i++) CHECK(!(d[i].effective|d[i].permitted|d[i].inheritable));
    uid_t r,e,s;
    gid_t gr,ge,gs;
    CHECK(!getresuid(&r,&e,&s) && r==uid && e==uid && s==uid);
    CHECK(!getresgid(&gr,&ge,&gs) && gr==uid && ge==uid && gs==uid);
    CHECK(getgroups(2,current)==group_count && !memcmp(current,app_groups,group_count*sizeof(gid_t)));
    CHECK(prctl(PR_GET_NO_NEW_PRIVS,0,0,0,0)==1 && !prctl(PR_SET_DUMPABLE,0,0,0,0));
}
/* One unnamed control connection per invocation. Peer credentials, not
 * argv, decide the application uid. Only the dropped init reads the frame. */
static int control(const char *name) {
    struct sockaddr_un a={.sun_family=AF_UNIX};
    size_t n=strlen(name);
    CHECK(n>16 && n+1<=sizeof(a.sun_path));
    memcpy(a.sun_path+1,name,n);
    int fd=socket(AF_UNIX,SOCK_STREAM|SOCK_CLOEXEC,0);
    CHECK(fd>=3 && !connect(fd,(void*)&a,sizeof(a.sun_family)+1+n));
    struct ucred c;
    socklen_t size=sizeof(c);
    CHECK(!getsockopt(fd,SOL_SOCKET,SO_PEERCRED,&c,&size) && size==sizeof(c));
    CHECK(c.pid>0 && c.gid==c.uid);
    uid=c.uid;
    CHECK(uid%100000>=10000 && uid%100000<20000);
    return fd;
}
static void exact(int fd, void *p, size_t n) {
    CHECK(recv(fd,p,n,MSG_WAITALL)==(ssize_t)n);
}
static char *field(int fd,size_t *left) {
    uint8_t b[4];
    exact(fd,b,4);
    size_t n=(size_t)b[0]<<24 | b[1]<<16 | b[2]<<8 | b[3];
    CHECK(n < 131072 && n < *left);
    *left-=n+1;
    char *s=malloc(n+1);
    CHECK(s);
    exact(fd,s,n);
    CHECK(!memchr(s,0,n));
    s[n]=0;
    return s;
}
static void get_pipes(int fd,int pipes[3],int core) {
    char byte;
    union { struct cmsghdr align; unsigned char buf[CMSG_SPACE(sizeof(int)*3)]; } u;
    struct iovec io={&byte,1};
    struct msghdr msg={.msg_iov=&io,.msg_iovlen=1,.msg_control=u.buf,.msg_controllen=sizeof(u.buf)};
    CHECK(recvmsg(fd,&msg,MSG_CMSG_CLOEXEC)==1 && byte=='P' && !(msg.msg_flags&MSG_CTRUNC));
    struct cmsghdr *c=CMSG_FIRSTHDR(&msg);
    CHECK(c && c->cmsg_level==SOL_SOCKET && c->cmsg_type==SCM_RIGHTS && c->cmsg_len==CMSG_LEN(3*sizeof(int)));
    memcpy(pipes,CMSG_DATA(c),3*sizeof(int));
    for (int i=0;i<3;i++) {
        struct stat st;
        CHECK(pipes[i]>2 && !fstat(pipes[i],&st));
        CHECK(S_ISFIFO(st.st_mode) || (!core && i==0 && S_ISCHR(st.st_mode)));
    }
}
static int result(int status) {
    return WIFEXITED(status) ? WEXITSTATUS(status) : 128+WTERMSIG(status);
}
static int reap(pid_t child) {
    int status;
    CHECK(waitpid(child,&status,0)==child);
    return result(status);
}

/* Interactive master belongs to the app, not to su. Only allocate AFTER
 * dropping all privileges. The slave becomes the shell's controlling tty. */
static int terminal(int fd) {
    int m=posix_openpt(O_RDWR|O_NOCTTY|O_CLOEXEC);
    CHECK(m>=3 && !grantpt(m) && !unlockpt(m));
    char name[128];
    CHECK(!ptsname_r(m,name,sizeof(name)));
    int s=open(name,O_RDWR|O_NOCTTY|O_CLOEXEC|O_NOFOLLOW);
    CHECK(s>=3 && isatty(s));
    char byte='T';
    union { struct cmsghdr align; unsigned char buf[CMSG_SPACE(sizeof(int))]; } u={0};
    struct iovec io={&byte,1};
    struct msghdr msg={.msg_iov=&io,.msg_iovlen=1,.msg_control=u.buf,.msg_controllen=sizeof(u.buf)};
    struct cmsghdr *c=CMSG_FIRSTHDR(&msg);
    c->cmsg_level=SOL_SOCKET; c->cmsg_type=SCM_RIGHTS; c->cmsg_len=CMSG_LEN(sizeof(int));
    memcpy(CMSG_DATA(c),&m,sizeof(m));
    CHECK(sendmsg(fd,&msg,MSG_NOSIGNAL)==1);
    close(m);
    return s;
}
/* No arbitrary pid is accepted. Only after dropping to the app uid, reap
 * our *own* children. WNOWAIT pins a child against pid reuse until reaped.
 * Android GKI often has no /proc/.../children. Inspect proc only when exit
 * cleanup actually has remaining adoptees. */
static int own_child(pid_t p) {
    if (p<=1 || p==getpid()) return 0;
    siginfo_t inf={0};
    return !waitid(P_PID,(id_t)p,&inf,WEXITED|WNOHANG|WNOWAIT) && inf.si_pid==0;
}
static void stop_child(pid_t p) {
    if (!own_child(p)) return;
    if (getpgid(p)==p) (void)kill(-p,SIGKILL);
    (void)kill(p,SIGKILL);
}
static void finish_tree(pid_t primary, int code) {
    if (private_pid) _exit(code);
    if (primary>1) stop_child(primary);
    for (int round=0;round<16;round++) {
        int st; pid_t seen;
        do { seen=waitpid(-1,&st,WNOHANG); } while (seen>0 || (seen<0 && errno==EINTR));
        if (seen<0 && errno==ECHILD) break;
        if (round==0 && primary>1) { usleep(3000); continue; }
        DIR *d=opendir("/proc"); if (!d) break;
        struct dirent *e;
        while ((e=readdir(d))) {
            char *end; long n=strtol(e->d_name,&end,10);
            if (!*end && n>1 && n<=INT32_MAX) stop_child((pid_t)n);
        }
        closedir(d); usleep(4000);
    }
    _exit(code);
}
static void init_guest(int fd, int mode) {
    CHECK((!private_pid || getpid()==1) && getuid()==uid && geteuid()==uid && uid!=0);
    int tty=mode==2;
    pid_t p=fork();
    CHECK(p>=0);
    if (!p) {
        execl(SHELL,"sh","-c",":",(char*)NULL);
        _exit(126);
    }
    for (;;) {
        int st;
        pid_t done=waitpid(p,&st,WNOHANG);
        if (done==p) { CHECK(!result(st)); break; }
        struct pollfd probe={.fd=fd,.events=POLLIN};
        CHECK(done==0 && poll(&probe,1,10)==0);
    }
    CHECK(write(fd,conservative?"L":private_pid?"R":"M",1)==1);
    int pipes[3];
    if (tty) pipes[0]=pipes[1]=pipes[2]=terminal(fd);
    else get_pipes(fd,pipes,mode==1);
    CHECK(write(fd,"F",1)==1);
    size_t left=512*1024;
    char *env[1025]={NULL};
    char *cwd=field(fd,&left);
    CHECK(*cwd=='/' && strlen(cwd)<4096);
    if (chdir(cwd)) { (void)write(fd,"W",1); _exit(125); }
    char *cmd=field(fd,&left);
    CHECK(!tty || !*cmd);
    for (size_t i=0;;i++) {
        char *s=field(fd,&left);
        if (!*s) break;
        CHECK(i<1024 && strchr(s,'='));
        env[i]=s;
    }
    char commit;
    exact(fd,&commit,1);
    CHECK(commit=='!');
    CHECK(write(fd,"C",1)==1);
    alarm(0);
    p=fork();
    CHECK(p>=0);
    if (!p) {
        close(fd);
        CHECK(!prctl(PR_SET_PDEATHSIG,SIGKILL) && getppid()!=0);
        CHECK(setsid()>=0);
        if (tty) CHECK(!ioctl(pipes[0],TIOCSCTTY,0));
        for (int i=0;i<3;i++) CHECK(dup2(pipes[i],i)==i);
        char *args[]={SHELL,tty?"-i":"-c",tty?NULL:cmd,NULL};
        execve(args[0],args,env);
        _exit(126);
    }
    close(pipes[0]);
    if (!tty) close(pipes[2]);
    /* Keep stdout open until completion, even for `exec >file; long_job`.
     * FreshProcessShell starts its final bounded reap when it sees EOF. */
    /* PID 1 or the per-command subreaper owns orphan cleanup. */
    struct pollfd ctrl={.fd=fd,.events=POLLIN};
    for (;;) {
        int status;
        pid_t done=waitpid(-1,&status,WNOHANG);
        if (done==p) finish_tree(0,result(status));
        if (done>0) continue;
        CHECK(!done);
        int ev=poll(&ctrl,1,30);
        if (ev<0 && errno==EINTR) continue;
        if (ev!=0) finish_tree(p,130);
    }
}


static void clean(void) {
    CHECK(!clearenv());
    umask(0022);
    sigset_t empty;
    sigemptyset(&empty);
    CHECK(!sigprocmask(SIG_SETMASK,&empty,NULL));
    signal(SIGCHLD,SIG_DFL);
    signal(SIGPIPE,SIG_DFL);
    int f=open("/dev/null",O_RDWR);
    CHECK(f>=0);
    for (int i=0;i<3;i++) CHECK(dup2(f,i)==i);
    DIR *d=opendir("/proc/self/fd");
    CHECK(d);
    struct dirent *entry;
    while ((entry=readdir(d))) {
        int n=atoi(entry->d_name);
        if (n>2 && n!=dirfd(d)) close(n);
    }
    closedir(d);
}
static int atom(const char *s) {
    return *s && *s!='.' && strlen(s)<=128 &&
        !s[strspn(s,"abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789_.-")];
}
int main(int argc,char **argv) {
    CHECK(argc==7 && atom(argv[1]) && atom(argv[2]) && atom(argv[3]));
    CHECK(strlen(argv[4])==1 && *argv[4]>='0' && *argv[4]<='2');
    int mode=*argv[4]-'0';
    CHECK(*argv[5] && strlen(argv[5])<=3 && !argv[5][strspn(argv[5],"0123456789")]);
    unsigned ro=atoi(argv[5]);
    CHECK(!(ro & ~241u));
    CHECK(!strcmp(argv[6],"0") || !strcmp(argv[6],"1"));
    int local=*argv[6]=='1';
    /* External workspace policy arrives via the authenticated G handshake. */
    CHECK(!getuid() && !geteuid());
    clean();
    int fd=control(argv[1]);
    peer_groups(fd);
    // Some Android GKI builds explicitly disable CONFIG_PID_NS. A mount
    // namespace and chroot are still mandatory. Never retry the command.
    struct stat ns;
    private_pid = !lstat("/proc/self/ns/pid", &ns);
    CHECK(private_pid || errno==ENOENT);
    CHECK(!unshare(CLONE_NEWNS | (private_pid ? CLONE_NEWPID : 0)));

    CHECK(!mount(NULL,"/",NULL,MS_REC|MS_PRIVATE,NULL));
    pid_t p=fork();
    CHECK(p>=0);
    if (p) {
        close(fd);
        drop();
        return reap(p);
    }
    if (!private_pid) CHECK(!prctl(PR_SET_CHILD_SUBREAPER,1,0,0,0));
    struct timeval policy_timeout={.tv_sec=8};
    CHECK(!setsockopt(fd,SOL_SOCKET,SO_RCVTIMEO,&policy_timeout,sizeof(policy_timeout)));
    if(protect_plan(fd,!local&&(ro&1))) {
        /* If a provider vanishes or the kernel has no new mount API, a
         * conservative read-only storage view still permits reading/calls.
         * Bind only the top storage tree: never write to the parent namespace. */
        if (!guarded || hide_aliases() || mount("/storage","/storage",NULL,MS_BIND|MS_REC,NULL) ||
            !storage_fallback()) { (void)write(fd,"X",1); _exit(125); }
        conservative=1;
    }
    prepare(argv[2],argv[3],ro,mode==1,local);
    drop();
    struct timeval tv={.tv_sec=15};
    CHECK(!setsockopt(fd,SOL_SOCKET,SO_RCVTIMEO,&tv,sizeof(tv)));
    init_guest(fd,mode);
    return 125;
}
