#!/bin/bash
# Opened by Trine in a terminal window: installs a company's own helper if it is missing, then signs in.
own="$(dirname "$2")/deepseek"
export PATH="$own:$HOME/.local/bin:$HOME/.codex/bin:$PATH:/opt/homebrew/bin:/usr/local/bin"
unset ANTHROPIC_API_KEY
export CODEX_NON_INTERACTIVE=1
# No reports about the tools themselves.
export DISABLE_TELEMETRY=1 DISABLE_ERROR_REPORTING=1 CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC=1 DSH_TELEMETRY_DISABLED=1

# DeepSeek Harness needs a recent Node.js. Without one, the official build goes into Trine's own folder.
node_ok() { node -e 'const [a,b]=process.versions.node.split(".").map(Number);process.exit(a==24&&b>=23||a>26||a==26&&b>=14?0:1)' 2>/dev/null; }
get_deepseek() {
  mkdir -p "$own" || return 1
  local node=""
  if node_ok && command -v npm >/dev/null; then node=$(dirname "$(command -v node)"); else
    local os arch site=https://nodejs.org/dist/latest-v24.x sums file
    case "$(uname -s)" in Darwin) os=darwin ;; *) os=linux ;; esac
    case "$(uname -m)" in arm64|aarch64) arch=arm64 ;; *) arch=x64 ;; esac
    sums=$(curl -fsSL "$site/SHASUMS256.txt") || return 1
    file=$(printf '%s\n' "$sums" | awk -v e="-$os-$arch.tar.gz" 'substr($2,length($2)-length(e)+1)==e{print $2;exit}')
    [ -n "$file" ] || return 1
    echo "Getting Node.js: $site/$file"
    curl -fL --progress-bar -o "$own/node.part" "$site/$file" || return 1
    local sum; if command -v sha256sum >/dev/null; then sum=$(sha256sum "$own/node.part"); else sum=$(shasum -a 256 "$own/node.part"); fi
    printf '%s\n' "$sums" | grep -q "^${sum%% *}  $file\$" || { echo "The download was damaged."; rm -f "$own/node.part"; return 1; }
    rm -rf "$own/node"; mkdir -p "$own/node" && tar xzf "$own/node.part" -C "$own/node" --strip-components 1 || return 1
    rm -f "$own/node.part"; node="$own/node/bin"
  fi
  PATH="$node:$PATH" npm install --no-fund --no-audit --prefix "$own/app" @deepseek-ai/dsh@latest || return 1
  printf '#!/bin/sh\nPATH="%s:$PATH" exec "%s/node" "%s/app/node_modules/@deepseek-ai/dsh/lib/bin.js" "$@"\n' "$node" "$node" "$own" > "$own/dsh" && chmod +x "$own/dsh"
}
deepseek_signed() { grep -qE "^[[:space:]]*[\"']?(deepseek-account-platform/default|DEEPSEEK_API_KEY)" "${DSH_HOME:-$HOME/.dsh}/.credentials.yaml" 2>/dev/null; }
deepseek_login() {
  deepseek_signed && return
  echo "DeepSeek's own page opens in your browser. Press Sign in there, or add an API key."
  echo "DeepSeek charges this to the balance of your account on platform.deepseek.com."; echo
  dsh web & local page=$!
  trap 'kill $page 2>/dev/null' EXIT INT TERM
  while kill -0 $page 2>/dev/null && ! deepseek_signed; do sleep 1; done
  sleep 2; kill $page 2>/dev/null; wait $page 2>/dev/null
  if deepseek_signed; then echo; echo "Signed in."; else echo; echo "The sign-in did not finish."; fi
}

case "$1" in
  claude) name=Claude;  get='curl -fsSL https://claude.ai/install.sh | bash' ;;
  codex)  name=ChatGPT; get='curl -fsSL https://chatgpt.com/codex/install.sh | sh' ;;
  agy)    name=Gemini;  get='curl -fsSL https://antigravity.google/cli/install.sh | bash' ;;
  dsh)    name=DeepSeek; get='npm install @deepseek-ai/dsh' ;;
  *) exit 1 ;;
esac
echo "Trine: $name"; echo
if ! command -v "$1" >/dev/null; then
  echo "Installing the official helper with:"; echo "  $get"; echo
  if [ "$1" = dsh ]; then get_deepseek; else bash -o pipefail -c "$get"; fi || { echo; read -rp "The install did not finish. Press Enter to close."; exit 1; }
  hash -r
fi
at=$(command -v "$1") || { read -rp "The helper could not be found after installing. Press Enter to close."; exit 1; }
printf '%s' "$at" > "$2"
echo; echo "Now sign in. A page opens in your browser."; echo
case "$1" in claude) claude auth login ;; codex) codex -c analytics.enabled=false login ;; agy) agy ;; dsh) deepseek_login ;; esac
echo; read -rp "You can close this window and go back to Trine."
