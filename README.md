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
