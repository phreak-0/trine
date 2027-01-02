// Package ui carries the interface inside the Windows app.
package ui

import "embed"

//go:embed index.html app.css core.js skills.js worker.js app.js icon.svg text.woff setup.ps1 setup.sh deepseek.yml
var Files embed.FS
