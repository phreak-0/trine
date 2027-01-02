# Changelog

## 6.2 (2 January 2027)
- "Control my computer" now stays on: every message goes to the computer until you say stop. A small island at the top shows it, with a Stop button, on the phone also over other apps where Android or Xiaomi allow it
- On the computer itself, "open Brave" works without "on my computer", also with a typing mistake
- Much faster: opening apps and sites, searching, the volume and music need no AI. For tasks, one Claude stays open instead of a new one for each step, and it acts while it is still writing
- ChatGPT can use the computer too
- Linux with X11: Trine could quit while an AI used the computer. Fixed
- An AI on the computer can ask to run a command. You see it first and say: only this time, until Trine closes, or no. Commands that can delete, install, send or change the system ask every time
- Notifications show in the island of HyperOS 3, when Xiaomi allows it for Trine, and in the status bar from Android 16
- Chats from Claude Code no longer appear several times, and pins come along where the source has them
- The black theme is only black

## 6.1 (2 January 2027)
- New: Privacy, in Settings. It blocks the usage and error reports of the tools of Claude, ChatGPT and DeepSeek, on computers as well as on phones. It is on from the start, with a switch for each
- Offline only: one switch, and only models on your own devices can answer
- The way to each company's own setting for training on your chats, and a plain list of what goes where

## 6.0 (2 January 2027)
- A new black look with its own light. Liquid glass on the message box, and blur on the side panel, menus and settings. Choose a grey or a blue light, or none, in Appearance. The older themes are still there
- Trine for macOS, for Apple silicon and Intel
- DeepSeek, through its own tool DeepSeek Harness on computers, or with an API key anywhere. DeepSeek charges that to the balance of your account. Without costs, run DeepSeek offline on your device
- All models in one list. Under "More models": Claude Sonnet and Fable, more of ChatGPT and Gemini, and everything your API keys offer
- More models that run on your device, also DeepSeek R1, GPT-OSS and uncensored (abliterated) ones, on computers and on phones. They moved to Settings, Models, and the separate tab is gone
- Brings in the chats that you export from DeepSeek
- The side panel can be hidden on computers

## 5.2 (29 December 2026)
- Chats from Claude Code and Codex arrive by themselves on Windows and Linux. Trine asks once, then looks in their folders on this computer. A linked phone gets them too
- Only what you and the AI wrote is taken, not the files that the tools read. A chat that you delete in Trine stays deleted

## 5.1 (28 December 2026)
- Using the phone and the computer is much faster. Trine no longer waits a fixed time after each step: it goes on as soon as the screen rests
- "Open Spotify on my PC" happens at once, without an AI. Longer tasks open their first app the same way
- With Auto, a fast model takes the small steps. A strong one takes over when it gets stuck
- On computers, the next Claude is already started while the last one answers
- On phones, taps, swipes and keys go straight to Android instead of starting a program each time

## 5.0 (28 December 2026)
- The small button goes away at once after Stop, and by itself after a result
- It keeps its place and size when the phone is turned or unfolded

## 4.9 (28 December 2026)
- While an AI uses the phone, only a small button stays on top, at the edge. Tap it to see what happens and to stop, or drag it anywhere. It moves away by itself when the AI needs that spot, and opens only for a question
- A color picker made for Trine, in place of the old one from Android

## 4.8 (28 December 2026)
- No separate pages for the computer and the phone any more. Ask in any chat: "open Spotify on my PC", "on the phone, find a lo-fi mix on YouTube"
- When phone access is on, an AI can also start this by itself, from less clear words. It asks before the first time in a chat
- The screen of the other device shows small inside the answer. Tap it to see it large and to use it by hand. "Control my PC" and "show my phone" open it directly
- Clear requests in English and Romanian start at once, without asking an AI first

## 4.7 (28 December 2026)
- An AI can use the phone: open This phone, say what to do, and it opens apps, taps, swipes and types. It asks before it sends, buys or deletes
- Use the phone from the computer, with mouse and keyboard: My phone, in the side panel of the computer
- A bar with a Stop button stays on top of every app while the phone is used
- It works through Android's wireless debugging. You pair once with the code that Android shows, and start it again after each restart of the phone
- It needs Android 11 or newer and is off until you allow it. It does not type in password fields, and leaves Trine and Android's permission questions alone

## 4.6 (28 December 2026)
- Connecting to the computer is sturdier. The computer now also looks for the phone by itself, replaces connections that died, and copes with clocks that differ. When it still fails, the phone says exactly why, and the computer shows when it last saw the phone
- The computer tab works like the main chat: your messages, the answer, and the steps folded away. The chat stays until you erase it, and the AI understands follow-ups
- One screen, chosen automatically: the one where the last window opened. The touchpad and the screen buttons are gone
- Simpler settings on the phone: 7 pages instead of 15
- A page of its own for updates, the last one, on phones and computers
- Trine looks for a new version every time it opens and shows it at the top of the screen
- The AI on your computer writes in the language of your task

## 4.5 (27 December 2026)
- Several monitors: the AI knows every screen, sees when something opens on another one, and goes there. It works on Hyprland and Sway, on X11 and on Windows
- The AI waits for programs that take a while to open, and no longer says that something is done without having seen it
- New computer tab on the phone: a button for each screen, a touchpad with tap, right click and scroll, and the name and state of the computer
- A lost connection comes back by itself, and the phone stays awake while you look at the computer

## 4.4 (27 December 2026)
- The phone reaches your computer after you close the window. Trine rests in the background and wakes only when the phone asks. You can switch that off under Settings, Your phone
- The picture of the screen stays quick when Trine is behind other windows or on another workspace
- "Connecting" no longer waits for minutes. The phone says what is wrong within seconds, and stops showing "connected" when it is not
- The computer tells you when your phone uses it while Trine is not in view

## 4.3 (27 December 2026)
- Trine updates itself from GitHub: it looks once a day, shows what is new, and installs it when you say so
- Every update has to carry Trine's own signature. Anything else is refused, and the old version stays
- Works on Android, Windows and Linux. On a computer the window goes on by itself with the new version

## 4.2 (27 December 2026)
- The phone finds your computer by itself. Check that both show the same number and say yes, with no code to type
- The computer now connects to the phone, so a firewall on the computer is no longer in the way
- An AI can use the computer that Trine runs on: open This computer in the side panel and give it a task. It cannot press anything in Trine itself
- Linux: typing into a browser from your phone no longer loses the spaces on Hyprland and other Wayland desktops
- New: Claude Mouse, an add-on in `mouse/` that lets the Claude desktop app use your screen, mouse and keyboard on Linux

## 4.1 (25 December 2026)
- When an AI works on your computer, you see its pointer glide to each place, on the phone and on the computer, with the picture live in between
- Without internet the local AI answers by itself, also when you chose another AI or phone access is on. It notices Wi-Fi that leads nowhere, and the other AIs come back by themselves

## 4.0 (25 December 2026)
- Control your computer from your phone on the same Wi-Fi: see the screen, click, type, and send files both ways
- Give an AI a task on your computer. It asks before it sends, buys, deletes or installs something
- Skills for Claude on Android, Windows and Linux, with REA built in, a list of good ones, and installing by command or link
- On a computer, the skills you already have in Claude Code are there too

## 3.7 (25 December 2026)
- Tables on phones no longer split words in the middle

## 3.6 (25 December 2026)
- Android: downloads show a notification with progress, time left and Cancel
- Android: a model download goes on when Trine is swiped away, waits when the internet drops, and picks up again after the app was closed
- Settings to let Trine run in the background
- Removed the "bigger message box" arrow

## 3.5 (25 December 2026)
- A delete button on every chat, with the yes or no at the top of the screen

## 3.4 (25 December 2026)
- Code has a clear box with its language and a Copy button, also in lists and in your own messages
- The command an AI wants to run is shown in its own box

## 3.3 (24 December 2026)
- Fixed labels that wrapped badly on the Security page and with large text

## 3.2 (24 December 2026)
- Android: approve commands with your fingerprint, and lock the app with it
- Choose how often an AI has to ask: once per answer, every time or never

## 3.1 (24 December 2026)
- Real blur is back on panels, menus and the message box

## 3.0 (24 December 2026)
- New design, new typeface and new logo
- Android: tools that the AI can download when you allow it, such as an APK builder, an EXE builder, Python, Node.js and Java
- The question for permission appears under the status bar

## 2.6 (24 December 2026)
- Fixed crashes with local AI on Android
- Local AI button in the side panel

## 2.5 (24 December 2026)
- Local AI on Android, Windows and Linux, with different models for phones and computers

## 2.4 (24 December 2026)
- The first version kept of the 2.x series: every AI in one chat and one interface, with no web pages inside the app
- Android: sign in on the phone itself, and phone access for files, alarms and apps
- Import of older chats

## 1.2 (24 December 2026)
- Sign in to each AI with its own account

## 1.0 (24 December 2026)
- First version: Auto, shared memory, themes and glass, with API keys
