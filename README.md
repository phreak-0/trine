<div align="center">

<img src="ui/icon.svg" width="88" alt="Trine logo">

# Trine

**ChatGPT, Claude, Gemini, DeepSeek and local AI in one conversation**

[![Release](../../raw/badges/release.svg)](https://github.com/phreak-0/trine/releases/latest)
[![Downloads](../../raw/badges/downloads.svg)](https://github.com/phreak-0/trine/releases)
[![Stars](../../raw/badges/stars.svg)](https://github.com/phreak-0/trine/stargazers)

[**Android**](https://github.com/phreak-0/trine/releases/latest/download/Trine.apk) · [**Windows**](https://github.com/phreak-0/trine/releases/latest/download/Trine.exe) · [**macOS**](#install) · [**Linux**](https://github.com/phreak-0/trine/releases/latest/download/trine-linux.tar.gz) · [All versions](https://github.com/phreak-0/trine/releases) · [Changelog](CHANGELOG.md)

<img src="docs/images/chat.png" alt="The same chat in Trine on a computer and on a phone">

</div>

Write a message and Trine sends it to the AI that suits it best. If one reaches its limit, another continues, and it knows what was said before. Sign in with the accounts you already have. No API key needed.

## Features

- **One chat, every AI.** Auto picks for each message, or you choose.
- **Shared memory.** Switching AI does not mean sending the whole chat again.
- **Use the computer.** Say "control my computer", and every message goes there until you say stop. Small things happen at once, without an AI. Commands run only after your yes.
- **Privacy.** Blocks the usage and error reports of the AI companies' tools. One switch lets only models on your own devices answer.
- **Local AI.** Works offline, on the phone and the computer: Qwen, Gemma, DeepSeek R1, GPT-OSS, and uncensored ones.
- **Your older chats.** Bring in exports from Claude, ChatGPT, Gemini and DeepSeek. Chats from Claude Code and Codex arrive by themselves.
- **Your computer from your phone.** The phone finds it by itself, even with the window closed. See the screen, click, type and send files. Same Wi-Fi only, encrypted.
- **AI that uses your computer.** Ask in any chat, on the computer or on the phone: “open Spotify on my PC”. It moves the mouse and types. It is told to ask before it sends, buys, deletes or installs something.
- **AI that uses your phone.** Ask in the same chat, and it opens apps, taps, swipes and types. Or use the phone yourself from the computer, with mouse and keyboard. Off until you allow it through wireless debugging, and a small button to stop it stays at the edge.
- **Phone access, if you turn it on.** The AI can write files, set alarms, open apps and build apps. You approve its commands.
- **Your look.** Black with liquid glass and blur, more themes, or your own colors.

<img src="docs/images/home.png" alt="The start screen on a computer and on a phone">
<img src="docs/images/themes.png" alt="The appearance settings on a computer and on a phone">

## Install

- **Android 8+, 64-bit:** open `Trine.apk` and allow installs from that source.
- **Windows 10 and 11:** open `Trine.exe`. It is not signed, so choose **More info**, then **Run anyway**.
- **macOS 12 and later:** paste this in Terminal. It puts Trine in Applications. Works best with Chrome, Edge or Brave installed; otherwise Trine opens as a browser tab. New, and not yet tested on a real Mac.
  ```bash
  curl -fsSL https://raw.githubusercontent.com/phreak-0/trine/main/install-mac.sh | bash
  ```
- **Linux x86-64:** `tar xzf trine-linux.tar.gz && ./trine --install`. Needs `curl` and a Chromium-based browser.

Then sign in: Claude needs Pro or higher, while free ChatGPT and Google accounts are enough. DeepSeek charges its answers to your balance there. You sign in on each company's own page, and Trine never sees your password.

## Good to know

- Trine looks on GitHub for a new version when it opens and asks before it installs one. You can turn that off.
- There is no Trine server and no tracking. Chats stay on your device, and messages go only to the AI that answers.
- On a computer, API keys are saved in `secrets.json` **without encryption**. On Android they are encrypted.
- An AI that controls your phone or computer can make mistakes, and text on a page can mislead it. Read what it asks, watch it, and close private things first.

<details>
<summary><b>Connect your phone to your computer</b></summary>

1. On the computer: Settings, **Your phone**. Turn on both switches.
2. On the phone: **My computer** in the side panel. Your computer shows up. Tap **Connect**, check that both show the same number, and say yes on both.

Controlling the computer works on Windows 10 and 11 (main screen), on Hyprland, Sway and other wlroots desktops, and on X11. KDE and GNOME need the X11 session. On a Mac, chats and AIs work from the phone, but not the control yet.

</details>

<details>
<summary><b>Build it yourself</b></summary>

`ui/` is the shared interface (JavaScript), `android/` is Java, `windows/` is Go and also builds for macOS, `desktop/` is Linux in Rust. `mouse/` is Claude Mouse, a separate add-on that gives the Claude desktop app your mouse on Linux.

```bash
cd desktop && cargo build --release                                                  # Linux
GOOS=windows GOARCH=amd64 go build -ldflags "-s -w -H windowsgui" -o Trine.exe ./windows   # Windows
GOOS=darwin GOARCH=arm64 go build -ldflags "-s -w" -o trine-app ./windows                  # macOS, then windows/mac.py
gradle -p android :app:assembleRelease                                               # Android
node --test tests/core.test.js                                                       # Checks
```

The Android signing key is not here. For your own, put it at `android/app/personal.jks` with the alias `trine` and set `TRINE_KEY_PASSWORD`. Without one you get a debug build.

</details>

<details>
<summary><b>Made with</b></summary>

- [llama.cpp](https://github.com/ggml-org/llama.cpp), MIT. `android/linux/engine.bin` is its official Android build b13699 without debug data
- [proot](https://github.com/green-green-avk/build-proot-android), GPL-2.0, and files from [Debian](https://github.com/debuerreotype/docker-debian-artifacts), various free licenses. Their source is at those links
- [REA](https://github.com/morluto/rea) by morluto, MIT, the built-in skill
- [Hanken Grotesk](ui/text-font-licence.txt), SIL Open Font License
- [unslop](https://github.com/heydamir/unslop) by Damir Sokolovsky, CC BY 4.0, for the design rules

</details>

## Star History

<a href="https://www.star-history.com/?type=date&repos=phreak-0%2Ftrine">
 <picture>
   <source media="(prefers-color-scheme: dark)" srcset="https://api.star-history.com/chart?repos=phreak-0/trine&type=date&theme=dark&legend=top-left" />
   <source media="(prefers-color-scheme: light)" srcset="https://api.star-history.com/chart?repos=phreak-0/trine&type=date&legend=top-left" />
   <img alt="Star History Chart" src="https://api.star-history.com/chart?repos=phreak-0/trine&type=date&legend=top-left" />
 </picture>
</a>

<sub>Trine is independent. It is not made or endorsed by OpenAI, Anthropic or Google.</sub>
