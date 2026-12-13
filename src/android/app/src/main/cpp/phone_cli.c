/* 2Agent native CLI; compile in src/main on Alpine aarch64:
 * gcc -std=c11 -Wall -Wextra -Werror -Os -fPIE -static-pie -s -Wl,-z,max-page-size=65536,-z,relro,-z,now cpp/phone_cli.c -o jniLibs/arm64-v8a/libphonecli.so */
#define _GNU_SOURCE
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>
#include <stdlib.h>
#include <string.h>
#include <stdio.h>
#include <stdint.h>
#include <stddef.h>
#include <errno.h>
#define OK(x) do { if (!(x)) { fputs("2Agent: native command unavailable\n", stderr); exit(69); } } while(0)
static void pump(int fd,void *buf,size_t len,int wr){
 char *p=buf;
 while(len){ssize_t n=wr?write(fd,p,len):read(fd,p,len);if(n<0 && errno==EINTR)continue;OK(n>0);p+=n;len-=(size_t)n;}
}
static void sendint(int fd,uint32_t n){pump(fd,&n,sizeof(n),1);}
static void str(int fd,const char *s){size_t n=strlen(s);OK(n<=1048576);sendint(fd,n);pump(fd,(void *)s,n,1);}
int main(int argc,char**argv){
 const char *path=getenv("MINIS_NATIVE_SOCKET"),*sid=getenv("MINIS_CHAT_SESSION_ID");
 const char *name=strrchr(argv[0],'/');name=name?name+1:argv[0];
 int mcp=!strcmp(name,"minis-mcp-cli");
 if(mcp||!strcmp(name,"minis-open")||!strcmp(name,"xdg-open")){
  const char *base=getenv("MINIS_CLI");char script[4096];OK(base&&*base=='/'&&argc<256);
  int len=snprintf(script,sizeof(script),"%s/%s",base,mcp?"mcp.zip":"open.sh");OK(len>0&&(size_t)len<sizeof(script));
  char *args[259];args[0]=mcp?"python3":"/system/bin/sh";args[1]=script;
  memcpy(args+2,argv+1,(size_t)argc*sizeof(char*));execvp(args[0],args);return 126;
 }
 struct sockaddr_un addr={.sun_family=AF_UNIX};
 OK(path&&strlen(path)<sizeof(addr.sun_path)-1&&argc>0&&argc<=256);
 memcpy(addr.sun_path+1,path,strlen(path));
 int fd=socket(AF_UNIX,SOCK_STREAM|SOCK_CLOEXEC,0);OK(fd>=0);
 OK(connect(fd,(struct sockaddr*)&addr,offsetof(struct sockaddr_un,sun_path)+1+strlen(path))==0);
 struct ucred peer;socklen_t n=sizeof(peer);
 OK(getsockopt(fd,SOL_SOCKET,SO_PEERCRED,&peer,&n)==0&&peer.uid==getuid());
 sendint(fd,0x46464F4E);sendint(fd,2);sendint(fd,getpid());sendint(fd,argc);
 for(int i=0;i<argc;i++)str(fd,argv[i]);
 sendint(fd,sid?1:0);
 if(sid){char buf[256];int written=snprintf(buf,sizeof(buf),"MINIS_CHAT_SESSION_ID=%s",sid);OK(written>0 && (size_t)written<sizeof(buf));str(fd,buf);}
 char cwd[4096];str(fd,getcwd(cwd,sizeof(cwd))?cwd:"/");
 uint32_t r[3];pump(fd,r,sizeof(r),0);OK(r[0]==0x52464F4E&&r[2]<=(128u<<20));
 char buf[16384];for(uint32_t left=r[2];left;){size_t want=left>sizeof(buf)?sizeof(buf):left;pump(fd,buf,want,0);pump(1,buf,want,1);left-=want;}
 close(fd);return (int)(r[1]&255);
}
