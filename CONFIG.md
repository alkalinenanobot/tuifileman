# Settings reference

Everything tuifileman reads from outside its own code, with the default of each setting. The same defaults, as
comments, are what the program writes into a new `config.ini` on its first start.

## The ini file

| | |
|---|---|
| Windows | `%APPDATA%\tuifileman\config.ini` |
| Linux, or when `APPDATA` is not set | `~/.tuifileman/config.ini` |

Plain INI: `[section]` headers, `key = value` lines, `#` or `;` comments. Keys are not case sensitive. Unknown keys
are ignored and a bad line or value only produces a warning (the first one is shown in the status line at start),
the default is used instead, so a typo never stops the program. Changes apply the next time the program starts. Deleting a line
gives back its default. A value in double quotes loses the quotes, unless it is a command line.

The program only ever edits single lines: the choices made in the Options menu and in the Run command dialog
(`theme.name`, `run.shell`, `run.keep_open`) are written back into your file with all comments kept.

The file is created once, from the defaults of that version. A file written by an older version does not get
the keys added later (they work with their defaults). To get the current commented file, rename yours and start
the program once, then move your values over.

Booleans accept `true`/`false`, `yes`/`no`, `on`/`off`, `1`/`0`.

| Key | Default | Meaning |
|---|---|---|
| **`[theme]`** | | |
| `name` | `dark` | Colour scheme: `dark`, `light`, `contrast` (high contrast) or `mc` (Midnight Commander look). An unknown name falls back to `dark` with a warning. Also switchable in the Options menu, which saves the choice. The command line takes `--theme` instead. |
| **`[run]`** | | |
| `shell` | `cmd` (Windows), `bash` (Linux) | Shell the Run command (`Ctrl+O`) starts with, as last chosen in its dialog. Built in: `cmd`, `powershell`, `pwsh`, `wsl` (the last three when found on `PATH`) on Windows; `bash`, your login shell and `sh` on Linux, plus `cmd`, `powershell` and `pwsh` through WSL interop. |
| `keep_open` | `true` | `true`: the window stays open after the command (`cmd /k`, `-NoExit`, `exec bash`); on Linux the program waits for Enter. Remembered from the dialog. |
| `shell.NAME` | none | Adds a shell called `NAME` to the dialog; the value is the command line to start. `{cmd}` is replaced by the typed command (quotes in it become `\"`), without `{cmd}` the command is appended. Example: `shell.gitbash = "C:\Program Files\Git\bin\bash.exe" -c "{cmd}; exec bash"` |
| **`[viewer]`** | | |
| `line_numbers` | `true` | Line number gutter in the F3 text view (`L` toggles it while viewing). |
| `wrap` | `true` | Wrap long lines in the F3 text view instead of panning sideways (`W` toggles it while viewing). |
| `highlight` | `true` | Colour source files in the F3 text view by file extension (Java, C, C++, C#, JavaScript, TypeScript, Python, JSON, XML, HTML, CSS, YAML, INI, shell, batch, PowerShell, SQL, Markdown, Go, Rust, PHP, Ruby and more; `Makefile` and `Dockerfile` by name). The header shows the language. |
| `highlight_max_kb` | `1024` | Files larger than this many KB open without colour; the file is scanned once when it opens. |
| **`[image]`** | | |
| `chafa` | `chafa` | External renderer for image preview in F3 (png, jpg, gif, webp, svg, tiff, qoi): a name on `PATH` or a full path. Empty disables image preview (F3 then shows an info page). |
| `symbols` | `half+quad+space` | Character cells used for the picture: any `chafa --symbols` value, for example `block`, `half`, `ascii`. |
| `format` | `sixel` | `sixel`: real pixels, for sixel terminals (Windows Terminal 1.22+); `symbols`: coloured block characters, works in every terminal. `S` toggles it while viewing. |
| `cell_size` | `auto` | Terminal cell size in pixels for sixel pictures. `auto` asks the terminal (xterm window operation 16) and uses 10x20 when it does not answer; or a fixed `WIDTHxHEIGHT` such as `7x17`. Needed because Konsole on a scaled display and other terminals do not have Windows Terminal's 10x20 cells. |
| **`[pdf]`** | | |
| `pdfinfo` | `pdfinfo` | Poppler tool for the details page. A name on `PATH` or a full path. |
| `pdftoppm` | `pdftoppm` | Poppler tool for the page picture (shown through the `[image]` settings). |
| `pdftotext` | `pdftotext` | Poppler tool for the text view (`Tab`). |
| **`[video]`** | | |
| `ffprobe` | `ffprobe` | Details of video and audio files. |
| `ffmpeg` | `ffmpeg` | Preview frame (`Space`/`PgUp` step through frames). |
| `mpv` | `mpv` | Player (`P` plays the file inside the terminal). |
| `vo` | `sixel` | mpv video output: `sixel` (pixels inside the terminal; needs an mpv build with sixel, otherwise `tct` is used), `tct` (coloured half blocks, works with any build) or `gpu` (a separate window, full quality). |
| `cell_size` | `10x20` | Terminal cell size in pixels, `WIDTHxHEIGHT`, used to size the sixel picture. |
| `args` | empty | Extra mpv arguments, space separated, for example `--vo-sixel-dither=none`. |
| **`[editor]`** | | |
| `tab_size` | `4` | Width of a tab in the F4 editor; limited to 1..16. |
| `use_tabs` | `false` | `true`: the Tab key inserts a tab character, `false`: spaces. |
| `auto_indent` | `true` | Enter keeps the indentation of the current line. |
| `line_numbers` | `true` | Line number gutter in the editor (`Ctrl+L` toggles it). |
| `wrap` | `true` | Wrap long lines in the editor instead of panning sideways (`Alt+W` toggles it). `Up`/`Down`/`Home`/`End` then move by screen row. |
| `highlight` | `true` | Colour source files in the editor by file extension (the languages of the viewer's `highlight`); the colours follow every edit, undo and redo. |
| **`[sync]`** | | |
| `time_tolerance` | `2s` | Two files whose modified times differ by at most this count as having the same time: directory sync (`Ctrl+F9`), copy/move "overwrite older" and the `diff`/`sync`/`copy`/`move` commands (`--time-tolerance` overrides it there). A whole number with a unit `s`, `m` or `h` (`2s`, `90s`, `5m`, `1h`; without a unit it is seconds); `0` means the times must be exactly equal. |
| **`[text]`** | | |
| `fallback_encoding` | `windows-1252` | The single-byte charset for bytes that are not UTF-8. Find (`Alt+F7`, `find`) reads a file whose start is ASCII or UTF-8 as UTF-8 and only the bytes that are not valid UTF-8 in this charset (a windows-1252 `µ` after a long ASCII header, or both encodings mixed), and a file whose start is not UTF-8 wholly in it; the viewer, the editor and file compare use it for a whole file that is not UTF-8 (the viewer checks the first 16 MB). Any charset name with one byte per character that keeps ASCII (`windows-1250`, `ISO-8859-2`, `KOI8-R` ...), or `native`: the system code page when it is a single-byte one, else `windows-1252`. Not the system code page by default, as that is UTF-8 on Linux and macOS and the same file should read the same on every machine. `find --fallback-encoding` overrides it. |

## Not in the ini file

Command-line options override the file for that run: `--theme`, `--color auto|always|never`,
`--progress auto|bar|lines|json|none`, `--time-tolerance`, `--fallback-encoding` (`find`), `-t/--threads`.
`tuifileman <command> --help` lists all
options of a command.

| Where | Name | Effect |
|---|---|---|
| Environment | `NO_COLOR` | Any non-empty value turns colours off in the command line modes, as does `TERM=dumb`; `--color always` still forces them on. |
| Environment | `TFM_TRACE` | Set to anything (for example `1`) to print a startup timeline on stderr; for finding where a slow start goes. Every command then writes those lines to stderr, so unset it for scripts. |
| Java property | `-Dtfm.threads=N` | Number of threads for parallel copy, delete and scans, instead of the automatic choice per drive type (`--threads` sets the same). |
| Environment | `PATH` | Where the external tools above (`chafa`, Poppler, FFmpeg, mpv, shells) are looked up when a setting holds only a name. On Windows, a tool not found there is also looked up in the `PATH` stored in the registry and, for mpv, in the `MPV Player` / `mpv` folders under Program Files and `%LOCALAPPDATA%\Programs`. |

Other files the program keeps next to `config.ini`: `bookmarks.txt` (`Ctrl+D`), `run-history.txt` (the Run
command dialog) and `last-dirs.txt` (the folders of the left and right panel, written on every change; a start
without folder arguments opens them, and a folder that no longer exists falls back to the current folder; a panel
inside an archive is remembered as the folder of the archive). On Windows the JNA library is unpacked to
`%LOCALAPPDATA%\tuifileman\native\jnidispatch.dll` at first start.
