# BlindPilot for Android

Accessible AI chat for blind Android users, built for TalkBack and Backtalk. A native Kotlin port of [BlindPilot](https://github.com/serrebidev/BlindPilot).

[![Join SerrebiProjects on Telegram](https://img.shields.io/badge/Telegram-SerrebiProjects-2CA5E0?style=for-the-badge&logo=telegram&logoColor=white)](https://t.me/SerrebiProjects)

**Questions, bugs, or release news?** Join the [SerrebiProjects Telegram group](https://t.me/SerrebiProjects), the fastest place to get help.

More serrebi projects: [projects.serrebiradio.com](https://projects.serrebiradio.com)

## Features

- Conversation settings override the model, instructions, reasoning, temperature, maximum output, streaming, OpenRouter tools, sounds and completion previews. Restore defaults returns to the profile and general preferences.
- Browse messages by type lists prompts, answers, errors, thinking and tools. Details shows the recorded model and reported tokens and cost for new replies. Delete from here asks before removing the selected message and all later messages in this chat.
- Attach file offers documents, a camera preview photo and clipboard content. Choose a saved photo for full resolution. Remove attachments lets you remove one item or all of them. Pending attachments stay with the chat.


- Cloud chat: OpenRouter, OpenAI, ChatGPT plan sign-in, Claude, Gemini, Z.AI, Moonshot AI, Kimi, DeepSeek, Groq, Mistral, xAI, Ollama Cloud, Demon Route, Venice AI, Command Code, OpenCode Go, Ollama (local, editable base URL, API key optional; cleartext allowed only to localhost and 127.0.0.1), and any OpenAI-compatible service. Streaming, cancellation, attachments (images, PDF, UTF-8 text), OpenRouter server tools, and reasoning effort.
- Coding agents: [OpenCode](https://opencode.ai) 2 on a computer, or on this device inside a small Alpine Linux environment that BlindPilot installs for you. [Claude Code](https://code.claude.com) and [Codex](https://github.com/openai/codex) also run on this device. Sessions with history, live answers, tool rows, questions, slash commands, a shell command, agents such as plan and build, changed files read in words, a project file browser, model provider keys and browser sign-in, MCP servers, following a session that is already working, a terminal made for screen readers, the project's own web pages in your browser, and ZIP import and export of on-device projects. The agent asks before it runs commands, changes files, or leaves the project folder.
- Send while a chat is working: the message waits in a queue, or stops the current answer, as you choose in Preferences.
- Voice conversation: speak, hear the answer, and speak again. BlindPilot quick input can also be Android's digital assistant app.
- Long chats can compact themselves before the next message. Task status says what each running chat is doing and for how long.
- Pull request status: reads the state and checks of a public GitHub pull request that a message links to.
- Storage: shows what uses space and cleans up files that no conversation needs. Models you never use can be hidden from the model list, and one set of instructions can apply to every profile.
- Remote Hermes over its WebSocket gateway: sessions, history, slash commands, questions, and approvals.
- On-device models: llama.cpp runs GGUF models offline. Browse Hugging Face's GGUF index by most downloaded, most liked, trending, or recently updated. Or import a file or download from an address. Every download is checked against the publisher's SHA-256.
- Device assistance: an opt-in accessibility service lets a model read the screen and propose one action at a time. You approve every action, and Stop is always available in the app and in the notification. Your screen reader stays on.
- Open chats, like desktop Chat tabs: each chat works on its own answer while you read or write in another, and one that finishes off screen is announced by name. Device control, on-device models, and Hermes run one at a time.
- Thinking: when a model shares its thinking, a Thinking row before the answer gives its word count and opens to read or copy. Announced once, never streamed aloud, never saved.
- Profiles with system prompt, generation settings, and a default account and model. Conversation history with search, rename, export, and delete. Saved prompts.
- Conversation groups: use the Groups action to add a conversation to several groups. The Show button filters to one group, ungrouped conversations, or all conversations.
- Working sound: an optional soft tone every 2 or 5 seconds while a request runs (Preferences; off by default, never spoken announcements).
- Diagnostics: a redacted in-app log of app starts and status changes (Menu, Diagnostics) with copy and clear; capped at 256 KB. Messages are not logged; conversation titles can appear.
- Export in Markdown, Web page (HTML), or Plain text, and Copy conversation as plain text. Attachment names are listed in exports; attachment files are not included.
- Browse code blocks and Browse links across the whole open conversation, with copy, read, open, and copy-as-Markdown actions.
- Retry from here on a message or a response: a new conversation keeps the earlier history and puts that message and its attachments back in the composer without sending.
- Saved prompts keep your order (Move up, Move down) and can be edited, and Save as prompt and send (next to Send) saves the current message as a prompt and sends it.
- Find in all conversations: Search messages in the Conversations list searches message text, not just titles.
- Jump to latest response and Repeat last announcement in the menu.
- Model lists sort A to Z, Z to A, newest first, or oldest first.
- Ask aside: a separate question about the conversation so far, to any account and model. No tools, nothing saved.
- Compact conversation: summarizes all but the newest six messages into a new conversation. The original stays unchanged.
- Failed connections and busy services (HTTP 408, 429, 500, 502, 503, 504) are retried at most twice with cancellable waits, never after the answer has started.
- Preferences: read back each sent message, sounds for sent, answered and failed, a notification when a task finishes in the background (choosing it opens that conversation), and update checks at startup.
- Updates itself: Check for updates downloads the new version, checks it against the published SHA-256, and hands it to Android's installer. Accounts and conversations are kept.
- Usage report: an OpenRouter account's usage, limit and balance.
- Screen reader actions: swipe up or down on a message or conversation in TalkBack or Backtalk to choose an action. Messages offer read all, copy, edit, edit and resend, resend, regenerate, retry from here, save as prompt, new chat from here, ask aside, share, links, code blocks, and delete. Conversations offer open, rename, export, copy, and delete. Long press shows the same actions as a menu.

Keyboard: Control+Enter sends, Control+N or Control+T starts a new chat, Control+Tab and Control+Shift+Tab switch open chats, Control+W closes the current chat, Control+L lists conversations, Control+M opens the menu, Control+R jumps to the latest response, Control+Shift+R repeats the last announcement, and Escape stops this chat's task.

## Status

This is a pre-release. Samsung Galaxy AI integration waits on Samsung's partner SDK approval. Full TalkBack and Backtalk acceptance testing is still in progress.

## Install

Download the APK from the latest release and open it on the device. Android 9 or later on arm64 is required.

## Build

See [docs/DEVELOPMENT.md](docs/DEVELOPMENT.md).

## Remote conversations

Menu, Remote conversations drives a conversation on another computer signed in to the same Brynify account: choose the computer, open one of its BlindPilot conversations, and read its answer as it streams, send messages, stop the response, and answer its questions and permission prompts from here. Sign in with your Brynify account on this device first; the computer at the other end needs BlindPilot listening (its Brynify menu, Listen for requests). Sharing as View there limits this device to watching.

## Coding agents

On a computer, set a password in `OPENCODE_SERVER_PASSWORD`, run `opencode serve --hostname 0.0.0.0 --port 4096`, and add an account of the type Coding agent on a computer. HTTPS works anywhere. Plain HTTP works only to an address on your own network or Tailscale, and only after you allow it for that account. OpenCode 1 is not supported.

On this device, open Menu, Coding agent, On this device, and confirm the setup. It downloads about 150 MB. Then connect a model provider under Menu, Coding agent, Model providers.

Claude Code and Codex are separate installations on the same page, about 100 MB and 150 MB. After the installation, choose Sign in in the Coding agent menu. Claude Code takes a Claude account or an Anthropic API key, Codex a ChatGPT account or an OpenAI API key. For these two, the terminal, the changed files and the file browser use OpenCode's server, which needs no sign-in for that.

The on-device agent is not in a security sandbox. It runs with BlindPilot's own permissions, so a command you approve can read or change BlindPilot's data. New sessions ask before every command and file change; keep that on unless you trust the project. Settings, hooks, plugins and MCP servers that a project brings along are not loaded on this device, because they can start programs without asking. This includes `opencode.json`, `.claude/settings.json`, `.mcp.json` and `.codex/config.toml`.

## Speech and sound packs

Menu, Speech output and events selects the screen reader, Android text to speech or silent status text. Choose events individually. Enable live replies globally or in Conversation settings. Stop speech cancels pending app narration for the current reply. Control+Space sends or stops the open chat. Screen reader gestures remain under Android control.

Menu, Sound packs edits three sets of event tones. Choose Silent or preview a tone for each event. Save activates the pack. Enable event sounds and the working sound in Preferences.

## Credits

See [CREDITS.md](CREDITS.md) for where the ideas behind this project came from, and the third-party projects it builds on.
