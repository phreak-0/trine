# Claude Mouse

Lets Claude see your screen and use your mouse and keyboard on Linux (Hyprland and similar Wayland desktops, or X11).

    cargo build --release
    ./target/release/claude-mouse --install

1. Quit Claude completely and open it again.
2. Open "Claude Mouse" in your app menu to switch it on. Open it again to switch it off.
3. Ask Claude: "Take a screenshot with Claude Mouse."

- **Stop:** Super + Shift + Escape on Hyprland, or `claude-mouse off`.
- It starts off, and switches off after 30 minutes without use and when you log out.
- While it is on, screenshots of your whole screen go to Claude. Close private things first.
- When you move the mouse, Claude's next action is refused until it has looked again (Hyprland).
- It never types into a terminal or a password window (Hyprland).
- Claude is told to ask before it sends, buys, deletes or installs. That is an instruction, not a lock, so stay near the stop key.

For Claude Code: `claude mcp add -s user claude-mouse ~/.local/bin/claude-mouse`

Remove it: `~/.local/bin/claude-mouse --uninstall`

