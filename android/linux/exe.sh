# Makes Windows programs on the phone with Go.
export CGO_ENABLED=0 GOFLAGS=-mod=mod GOTOOLCHAIN=local GOTELEMETRY=off GOPATH=/root/go GOCACHE=/root/.cache/go; unset GOROOT
case "$1" in
new)
  d=$2; [ -n "$d" ] || { echo 'exe new DIR'; exit 1; }; [ -e "$d/go.mod" ] && { echo "$d already holds a program."; exit 1; }
  mkdir -p "$d" && cd "$d" || exit 1; n=$(basename "$PWD" | tr 'A-Z ' 'a-z-' | tr -cd 'a-z0-9-')
  printf 'module %s\n\ngo 1.27\n' "${n:-program}" > go.mod
  if [ "$3" = --window ]; then
    printf '<!DOCTYPE html>\n<html>\n<head>\n<meta charset="utf-8">\n<title>%s</title>\n</head>\n<body>\n<h1>%s</h1>\n</body>\n</html>\n' "$n" "$n" > index.html
    cat > main.go <<'G'
package main

import (
	"embed"
	"net"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
)

//go:embed index.html
var files embed.FS

// The page is the program's window. Edge is part of Windows and shows it without any browser buttons.
func main() {
	l, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		os.Exit(1)
	}
	go http.Serve(l, http.FileServerFS(files))
	edge := filepath.Join(os.Getenv("ProgramFiles(x86)"), `Microsoft\Edge\Application\msedge.exe`)
	data := filepath.Join(os.Getenv("LOCALAPPDATA"), filepath.Base(os.Args[0])+"-window")
	exec.Command(edge, "--app=http://"+l.Addr().String()+"/", "--user-data-dir="+data, "--no-first-run").Run()
}
G
  else
    printf 'package main\n\nimport "fmt"\n\nfunc main() {\n\tfmt.Println("Hello from %s")\n\tfmt.Print("Press Enter to close. ")\n\tfmt.Scanln()\n}\n' "$n" > main.go
  fi
  echo "Made $d. Change it, then run: exe build $d" ;;
build|linux)
  what=$1; d=$2; [ -f "$d/go.mod" ] || { echo "There is no go.mod in $d. Start with: exe help"; exit 1; }
  cd "$d" || exit 1; n=$(basename "$PWD"); mkdir -p build; f="-s -w"
  if [ $what = build ]; then export GOOS=windows GOARCH=amd64; o="build/$n.exe"; grep -q 'msedge.exe\|//trine:window' ./*.go && f="$f -H=windowsgui"; else export GOOS=linux GOARCH=amd64; o="build/$n"; fi
  go build $EXE_FLAGS -trimpath -ldflags "$f" -o "$o" . || exit 1
  echo "Built $PWD/$o, $(($(wc -c < "$o") / 1024)) KB"
  if [ -d /phone ]; then cp "$o" /phone/ && echo "Copied to /phone/$(basename "$o")"; fi ;;
*) cat <<'H'
exe new DIR             a small console program for Windows, in Go
exe new DIR --window    a program with its own window, drawn with HTML, CSS and JavaScript in index.html
exe build DIR           makes DIR/build/NAME.exe for 64-bit Windows and copies it to /phone when there is one
exe linux DIR           the same for 64-bit Linux

Only Go and HTML, without C libraries. Go packages from the internet work: run "go get NAME" in DIR.
A window made with Windows' own functions also works; put the line //trine:window into main.go to leave out the console.
The phone cannot run the .exe, so say that it has not been tried yet. Windows may warn about it, because it is not signed.
Work in /root/work, because programs cannot run from /phone.
H
esac
