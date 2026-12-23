# Credits

BlindPilot for Android is the native Kotlin port of [BlindPilot](https://github.com/serrebidev/BlindPilot), the screen-reader-first desktop app for AI coding agents. Same idea, rebuilt for TalkBack and Backtalk on phones, tablets, and Android TV.

The cloud providers it talks to (OpenRouter, OpenAI, Claude, Gemini, and the rest), and llama.cpp for on-device models, belong to their own projects. This app is a client and a shell around them.

The coding agent features follow ideas from [And Code](https://github.com/yuga-hashimoto/and-code) (MIT). The agent is [OpenCode](https://github.com/anomalyco/opencode) (MIT). On request, BlindPilot also downloads [Claude Code](https://code.claude.com), under Anthropic's own terms, and [Codex](https://github.com/openai/codex) (Apache-2.0). On-device, it runs in [Alpine Linux](https://alpinelinux.org); both are downloaded from their publishers when you set it up.

The APK includes unmodified builds of these programs from [Termux](https://github.com/termux/termux-packages), except that PRoot looks for `libtalloc.so` instead of `libtalloc.so.2`. PRoot runs as a separate program.

- [PRoot](https://github.com/termux/proot), GPL-2.0. Source and build recipe: [termux-packages, proot](https://github.com/termux/termux-packages/tree/master/packages/proot)
- [talloc](https://talloc.samba.org), LGPL-3.0. Build recipe: [termux-packages, libtalloc](https://github.com/termux/termux-packages/tree/master/packages/libtalloc)
- [libandroid-shmem](https://github.com/termux/libandroid-shmem), BSD-3-Clause

Questions and bug reports are welcome in the [SerrebiProjects Telegram group](https://t.me/SerrebiProjects). More serrebi projects: [projects.serrebiradio.com](https://projects.serrebiradio.com).


## About this project

- GitHub profile: [serrebidev](https://github.com/serrebidev)
- Repository (GitHub): [https://github.com/serrebidev/BlindPilot-Android](https://github.com/serrebidev/BlindPilot-Android)
- Repository (Forgejo): [https://git.serrebiradio.com/serrebi/BlindPilot-Android](https://git.serrebiradio.com/serrebi/BlindPilot-Android)
- Projects site: [projects.serrebiradio.com](https://projects.serrebiradio.com)
- Questions and bug reports: [SerrebiProjects Telegram group](https://t.me/SerrebiProjects)
