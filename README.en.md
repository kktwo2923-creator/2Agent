<p align="center"><img src="docs/brand/2agent.png" width="96" height="96" alt="2Agent"></p>

# 2Agent

> [Download 1.16.13 (63) · Android ARM64](https://github.com/kktwo2923-creator/2Agent/releases/tag/v1.16.13) · [Upgrade notes and known issues](docs/RELEASE-63.md) · [Network and composer bar](docs/RELEASE-59.md) · [Core profiles](docs/CORE-PROFILES.md)
>
> Test-signed APK (`com.ktwo.a2agent`). Updates builds 57–62 with the same certificate. Installs separately from 54 without migrating its data. Back up first and keep your old app. Known issues include stale usage statistics, mention replacement and missing final characters during retries.

[简体中文](README.md) · **English** · [Build](BUILDING.md) · [Architecture](docs/ARCHITECTURE.md) · [GPL v3](LICENSE)

2Agent is an Android AI assistant based on [OpenMinis 1.16](https://github.com/OpenMinis/OpenMinis/tree/91901db77349579890c2449d607a19e93caf5274). Switch the agent loop in an existing conversation without changing the model, copying files or starting over. Bring your own model provider.

| Core | Runtime | Tool execution |
| --- | --- | --- |
| Minis | Native Kotlin | Parallel where possible, with read-after-write ordering |
| FreeHand | Python, FreeHand 0.1.5 runtime (upstream main 2316b72e) | Sequential, mediated by Android |
| Pi | Node.js, Pi Agent Core 1.10.0 | Sequential, mediated by Android |

Android owns the provider connection, streaming, history, permissions, workspace and usage accounting. The two external cores run their upstream scheduling loops; this is not a port of their complete command-line applications.

## Getting started

1. Build the app as described in [BUILDING.md](BUILDING.md). Target: ARM64, Android 8.0+, application ID `com.ktwo.a2agent`.
2. Configure a provider and model. Standard chat with the native core does not require root.
3. Shell commands, the interactive terminal and the external loops require an authorized `su` and a compatible kernel. Use the storage settings to check the environment. The helper sets up a private mount view and drops privileges to the app UID before executing commands. There is no PRoot fallback.
4. In the chat overflow menu, open the core picker. Run the local self-test without a provider call, then select a core while idle. The setting belongs to the chat.

A new workspace prefers `Documents/2Agent/<session-id>` when permission is available, otherwise app-specific storage. Existing files are not moved automatically when permissions change. Use `$MINIS_WORKSPACE` in scripts. Protected folders are read-only to new shells. File tools follow the replacement confirmation policy. Back up important files separately.

## Development

```bash
git clone https://github.com/kktwo2923-creator/2Agent.git
cd 2Agent
node tools/bridge.test.mjs
```

The protocol tests use Node ≥ 22.19 and Python 3.12, with simulated provider responses. They are not a device or network test. See [verification](docs/VERIFICATION.md) for the scope of the Android checks.

## History and licensing

This repository was renamed from Pi-Agent. The previous Aether-based tree remains available at [`legacy/pi-agent`](https://github.com/kktwo2923-creator/2Agent/tree/legacy/pi-agent); the development branch [`feat/2agent-minis`](https://github.com/kktwo2923-creator/2Agent/tree/feat/2agent-minis) is preserved separately. Current `main` is the OpenMinis-based Android implementation, not a drop-in update for those package IDs.

Licensed under the [GNU General Public License v3.0](LICENSE), `GPL-3.0-only`, without warranty. See [third-party notices](THIRD_PARTY_NOTICES.md), [security guidance](SECURITY.md) and [contributing](CONTRIBUTING.md).
