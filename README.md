This is a graphical user interface to configure and flash the Soarer's Converter.
More information and images see https://deskthority.net/viewtopic.php?f=7&t=27533

To download installers for MacOS (M1/M2 or Intel), Linux and Windows, please click on "Releases" on the right (https://github.com/angryc/SCCUI/releases).

Code is based on the "notepad" example from JetBrains Compose for Desktop.


## Features

- Remap keys per layer (0-8) on a picture of your keyboard, and choose the function keys (FN1-FN8) that select a layer.
- Macros with all commands of the converter (PRESS, MAKE, BREAK, DELAY, SET/CLEAR/TOGGLE/ASSIGN_META, PUSH/POP_META, BOOT, ...), run on key press or release (`onbreak`).
- Alternative configs (`ifselect 1-7`), switched with a key mapped to `SELECT_n`.
- Forced scan code set (`force`).
- View > Config text: edit the complete config as text, with errors and hints shown while you type.
- Anything the graphical editor does not show (e.g. `include`, `ifset`, `ifkeyboard`) is kept and written back unchanged.

## Building

Needs JDK 17 or newer.

```
./gradlew test      # unit tests
./gradlew run       # start the app
./gradlew packageDmg / packageMsi / packageDeb
```

## Releases

GitHub Actions (`.github/workflows/build.yml`) runs the tests and builds DMGs for Apple Silicon and Intel Macs, an MSI for Windows and a DEB for Linux on every push. The installers are attached to the workflow run. Pushing a tag like `v1.2.0` also creates a GitHub release with the installers (a pre-release for tags like `v1.0.0-beta13`). Installers only take MAJOR.MINOR.PATCH, so a suffix is left out of the installer version.

SCCUI does everything itself: it assembles and disassembles configs (`config/Assembler.kt`, `config/Disassembler.kt`; the tests check byte for byte that the assembler gives the same result as Soarer's original scas v1.10) and talks to the converter over USB HID with [hid4java](https://github.com/gary-rowe/hid4java) (MIT, bundles hidapi for Windows, macOS and Linux) in place of scrd, scwr, scinfo and scboot (`converter/ConverterProtocol.kt`). Soarer's original tools (and on 64-bit Linux an `sctool` built from [thentenaar/sctools](https://github.com/thentenaar/sctools) by `scripts/build-sctools.sh`) are still bundled and only used if the converter cannot be opened over USB HID. On Linux a normal user needs access to the converter's device, for example a udev rule for USB ID 16c0:047d such as the one in sctools' `udev` folder.

The DMG is not signed. If macOS says the app is damaged, run `xattr -cr /Applications/SCCUI.app` once.
