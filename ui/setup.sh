#!/bin/bash
# Opened by Trine in a terminal window: installs a company's own helper if it is missing, then signs in.
export PATH="$HOME/.local/bin:$HOME/.codex/bin:$PATH"
unset ANTHROPIC_API_KEY
export CODEX_NON_INTERACTIVE=1
case "$1" in
  claude) name=Claude;  get='curl -fsSL https://claude.ai/install.sh | bash' ;;
  codex)  name=ChatGPT; get='curl -fsSL https://chatgpt.com/codex/install.sh | sh' ;;
  agy)    name=Gemini;  get='curl -fsSL https://antigravity.google/cli/install.sh | bash' ;;
  *) exit 1 ;;
esac
echo "Trine: $name"; echo
if ! command -v "$1" >/dev/null; then
  echo "Installing the official helper with:"; echo "  $get"; echo
  bash -o pipefail -c "$get" || { echo; read -rp "The install did not finish. Press Enter to close."; exit 1; }
  hash -r
fi
at=$(command -v "$1") || { read -rp "The helper could not be found after installing. Press Enter to close."; exit 1; }
printf '%s' "$at" > "$2"
echo; echo "Now sign in. A page opens in your browser."; echo
case "$1" in claude) claude auth login ;; codex) codex login ;; agy) agy ;; esac
echo; read -rp "You can close this window and go back to Trine."
