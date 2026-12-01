# BlindPilot for Android

Accessible AI chat for blind Android users, built for TalkBack and Backtalk. A native Kotlin port of [BlindPilot](https://github.com/serrebidev/BlindPilot).

[![Join SerrebiProjects on Telegram](https://img.shields.io/badge/Telegram-SerrebiProjects-2CA5E0?style=for-the-badge&logo=telegram&logoColor=white)](https://t.me/SerrebiProjects)

**Questions, bugs, or release news?** Join the [SerrebiProjects Telegram group](https://t.me/SerrebiProjects), the fastest place to get help.

More serrebi projects: [projects.serrebiradio.com](https://projects.serrebiradio.com)

## Features

- Cloud chat: OpenRouter, OpenAI, ChatGPT plan sign-in, Claude, Gemini, Z.AI, Moonshot AI, Kimi, DeepSeek, Demon Route, Command Code, OpenCode Go, Ollama (local, editable base URL, API key optional; cleartext allowed only to localhost and 127.0.0.1), and any OpenAI-compatible service. Streaming, cancellation, attachments (images, PDF, UTF-8 text), OpenRouter server tools, and reasoning effort.
- Remote Hermes over its WebSocket gateway: sessions, history, slash commands, questions, and approvals.
- On-device models: llama.cpp runs GGUF models offline. Browse Hugging Face's GGUF index by most downloaded, most liked, trending, or recently updated. Or import a file or download from an address. Every download is checked against the publisher's SHA-256.
- Device assistance: an opt-in accessibility service lets a model read the screen and propose one action at a time. You approve every action, and Stop is always available in the app and in the notification. Your screen reader stays on.
- Profiles with system prompt, generation settings, and a default account and model. Conversation history with search, rename, export, and delete. Saved prompts.
- Export in Markdown, Web page (HTML), or Plain text, and Copy conversation as plain text. Attachment names are listed in exports; attachment files are not included.
- Browse code blocks and Browse links across the whole open conversation, with copy, read, open, and copy-as-Markdown actions.
- Retry from here on a message or a response: a new conversation keeps the earlier history and puts that message and its attachments back in the composer without sending.
- Saved prompts can be edited, and Save as prompt and send (next to Send) saves the current message as a prompt and sends it.
- Find in all conversations: Search messages in the Conversations list searches message text, not just titles.
- Jump to latest response and Repeat last announcement in the menu.
- Model lists sort A to Z, Z to A, newest first, or oldest first.
- Screen reader actions: swipe up or down on a message or conversation in TalkBack or Backtalk to choose an action. Messages offer read all, copy, edit, edit and resend, resend, regenerate, retry from here, save as prompt, new chat from here, share, links, code blocks, and delete. Conversations offer open, rename, export, copy, and delete. Long press shows the same actions as a menu.

Keyboard: Control+Enter sends, Control+N starts a new chat, Control+L lists conversations, Control+M opens the menu, Control+R jumps to the latest response, Control+Shift+R repeats the last announcement, and Escape stops a running task.

## Status

This is a pre-release. Samsung Galaxy AI integration waits on Samsung's partner SDK approval. Full TalkBack and Backtalk acceptance testing is still in progress.

## Install

Download the APK from the latest release and open it on the device. Android 9 or later on arm64 is required.

## Build

See [docs/DEVELOPMENT.md](docs/DEVELOPMENT.md).

## Credits

See [CREDITS.md](CREDITS.md) for where the ideas behind this project came from, and the third-party projects it builds on.
