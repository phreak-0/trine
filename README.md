<div align="center">

<img src="ui/icon.svg" width="96" alt="Trine logo">

# Trine

### ChatGPT, Claude, Gemini and local AI in one conversation

[![Release](https://img.shields.io/github/v/release/phreak-0/trine?style=flat-square&label=release&color=111111)](https://github.com/phreak-0/trine/releases/latest)
[![Downloads](https://img.shields.io/github/downloads/phreak-0/trine/total?style=flat-square&color=111111)](https://github.com/phreak-0/trine/releases)
[![Stars](https://img.shields.io/github/stars/phreak-0/trine?style=flat-square&color=111111)](https://github.com/phreak-0/trine/stargazers)
![Platforms](https://img.shields.io/badge/Android%20%C2%B7%20Windows%20%C2%B7%20Linux-111111?style=flat-square)

[**Download**](https://github.com/phreak-0/trine/releases/latest) · [Features](#features) · [Pictures](#pictures) · [Install](#install) · [Build](#build-it-yourself) · [Changelog](CHANGELOG.md)

<br>

<img src="docs/images/chat.png" alt="The same chat in Trine on a computer and on a phone">

</div>

<br>

Write a message and Trine sends it to the AI that suits it best. If one reaches its limit, another continues, and it knows what was said before. You sign in with the accounts you already have, so no API key is needed.

## Features

| | |
|---|---|
| **One chat, every AI** | Auto picks an AI for each message, or you choose yourself. |
| **Shared memory** | Long chats are sent as short notes plus the newest messages, so switching AI does not mean sending everything again. |
| **Local AI** | Download an open model and chat offline, on the phone or the computer. It takes over by itself when the internet is gone. |
| **Your computer from your phone** | See the screen, click, type and send files both ways, or give an AI a task and watch it work. Same Wi-Fi only, encrypted, and off until you allow it. |
| **Skills for Claude** | REA is built in. Add others with a command such as `npx skills add owner/name`. On a computer, your Claude Code skills appear too. |
| **Phone access, if you turn it on** | The AI can write files, set alarms and open apps on Android. You approve its commands, with your fingerprint if you like. |
| **Tools on the phone** | With your permission the AI can download an APK builder, an EXE builder, Python, Node.js or Java, and use them. |
| **Your look** | Light, dark and OLED black, themes, your own colors, glass and blur. |

## Pictures

<div align="center">

**Start screen**

<img src="docs/images/home.png" alt="The start screen on a computer and on a phone">

**Themes and glass**

<img src="docs/images/themes.png" alt="The appearance settings on a computer and on a phone">

<sub>Each picture shows the desktop app with the Android app in front. The chats are examples.</sub>

</div>

## Install

| System | File | Size |
|---|---|---|
| **Android** 8 or newer, 64-bit | [Trine.apk](https://github.com/phreak-0/trine/releases/latest/download/Trine.apk) | 27 MB, with the local AI engine |
| **Windows** 10 and 11 | [Trine.exe](https://github.com/phreak-0/trine/releases/latest/download/Trine.exe) | 8 MB |
| **Linux** x86-64 | [trine-linux.tar.gz](https://github.com/phreak-0/trine/releases/latest/download/trine-linux.tar.gz) | under 1 MB |

**Android** (8 or newer, 64-bit): open `Trine.apk` and allow installs from that source. Choose your AIs on the first screen and sign in. No PC is needed.

**Windows:** put `Trine.exe` in its own folder and open it. Windows may say the publisher is unknown, because the app is not signed: choose **More info**, then **Run anyway**.

**Linux:**

```bash
tar xzf trine-linux.tar.gz
./trine --install
```

Trine then appears in your app launcher. It needs `curl` and a Chromium-based browser, whose engine draws the window. To pick one: `TRINE_BROWSER=brave trine`.

## How a message travels

```mermaid
flowchart LR
    You([Your message]) --> Auto{Auto}
    Notes[(Shared notes<br>on your device)] --> Auto
    Auto --> C[Claude]
    Auto --> G[ChatGPT]
    Auto --> M[Gemini]
    Auto --> L[Local AI]
    C & G & M & L --> A([One conversation])
    A --> Notes
```

If the chosen AI is at its limit or cannot be reached, Auto moves on to the next one.

## Signing in

| AI | Account | How it connects |
|---|---|---|
| Claude | Claude Pro or higher | Claude Code, Anthropic's own app |
| ChatGPT | A free account is enough | Codex, OpenAI's own app |
| Gemini | A free Google account is enough | Antigravity, Google's own app |
| Local AI | None | Models from Hugging Face, run with llama.cpp |

Trine downloads each company's app from its official address and you sign in on that company's own page. Trine never sees your password. Each account keeps its own limits, and the companies can change them.

## Control your computer from your phone

1. On the computer: Settings, **Your phone**. Turn on *Let my phone use this computer* and *Let my phone control this computer*.
2. On the phone: **My computer** in the side panel. Type the code once.

Tap to click, hold for a right click, slide to scroll, two fingers to zoom. Or write a task and an AI that can see pictures (Claude, ChatGPT, or Gemini with a key) does it step by step. You see its pointer move to each place before it clicks.

The AI only gets the mouse, the keyboard and your visible files. It has no command line of its own, and it is told to ask before it sends, buys, deletes or installs anything. It can still make mistakes, and text on a page can try to mislead it, so watch it and close private things first. What it sees goes to that AI's company.

| System | Works |
|---|---|
| Windows 10 and 11 | Yes, the main screen. Apps that run as administrator cannot be controlled |
| Linux: Hyprland, Sway and other wlroots desktops, or X11 | Yes |
| Linux: KDE or GNOME on Wayland | No. Choose the X11 session if there is one |

## Privacy and safety

- There is no Trine server and no tracking. Messages go from your device to the AI that answers.
- Chats stay on your device: in `~/.local/share/trine`, in `%APPDATA%\Trine`, or inside the app on Android.
- API keys are encrypted by the key store on Android. On a computer they are in `secrets.json` in that folder, **not encrypted**.
- Phone access is off until you turn it on, and starts with one folder. Files the AI deletes go to `.trine-trash` first.
- AI makes mistakes. Read a command before you allow it, and keep a backup of anything you cannot replace.

## Known limits

- Some phones close apps in the background. Settings, Local AI shows how to allow downloads to finish.
- Local models are simpler than Claude, ChatGPT and Gemini, and cannot use the phone.
- Trine 4.1 for Linux can lose spaces when you type into a browser from your phone on Hyprland and other Wayland desktops. This is fixed in the code here and will be in the next release.
- Android's **Force stop** ends everything. A model download goes on the next time you open Trine.

## Build it yourself

| Folder | What is in it |
|---|---|
| `ui/` | The whole interface, shared by every version (JavaScript, HTML, CSS) |
| `android/` | The Android app (Java) |
| `windows/` | The Windows app (Go) |
| `desktop/` | The Linux app (Rust, no outside packages) |
| `mouse/` | Claude Mouse, a separate add-on that gives the Claude desktop app your screen, mouse and keyboard on Linux (Rust) |
| `tests/` | Automatic checks |

```bash
# Linux
cd desktop && cargo build --release

# Windows, from any system with Go
GOOS=windows GOARCH=amd64 go build -trimpath -ldflags "-s -w -H windowsgui" -o Trine.exe ./windows

# Android, with the Android SDK
gradle -p android :app:assembleRelease
```

GitHub also builds all three after each push: open the **Actions** tab.

**Signing the Android app.** The release key is not in this repository. Without one you get a debug build, which cannot be installed over an official release. To use your own key:

```bash
keytool -genkeypair -keystore android/app/personal.jks -storetype PKCS12 -alias trine -keyalg RSA -keysize 3072 -validity 10000
export TRINE_KEY_PASSWORD=your-password
```

**Checks**

```bash
node --test tests/core.test.js
node tests/e2e.mjs       # needs Playwright and the Linux build
node tests/phone.mjs     # needs Playwright
node tests/remote.mjs    # needs Playwright, Xvfb and the Linux build
```

## Star history

<div align="center">

<a href="https://star-history.com/#phreak-0/trine&Date">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="https://api.star-history.com/svg?repos=phreak-0/trine&type=Date&theme=dark">
    <img src="https://api.star-history.com/svg?repos=phreak-0/trine&type=Date" width="720" alt="Star history of Trine">
  </picture>
</a>

If Trine is useful to you, a star helps others find it.

</div>

## Made with

- [llama.cpp](https://github.com/ggml-org/llama.cpp), MIT. `android/linux/engine.bin` is its official Android build b13699 without debug data
- [proot](https://github.com/green-green-avk/build-proot-android), GPL-2.0, and files from [Debian](https://github.com/debuerreotype/docker-debian-artifacts), various free licenses. Their source is at those links
- [REA](https://github.com/morluto/rea) by morluto, MIT, the built-in skill
- [Hanken Grotesk](ui/text-font-licence.txt), SIL Open Font License
- [unslop](https://github.com/heydamir/unslop) by Damir Sokolovsky, CC BY 4.0, for the design rules

Trine is independent. It is not made or endorsed by OpenAI, Anthropic or Google, and their names belong to them.
