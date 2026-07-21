<div align="center">

# Yomu

**Plugin for the Usagi App or other Kotatsu Forks.**

[![License: GPL v3](https://img.shields.io/badge/License-GPLv3-228B22.svg)](https://www.gnu.org/licenses/gpl-3.0)
[![Build](https://img.shields.io/github/actions/workflow/status/arranoust/yomu/publish.yml?branch=master&label=build)](https://github.com/arranoust/yomu/actions)

---
</div>

## Community

[![Telegram Channel](https://img.shields.io/badge/Telegram-Group-2CA5E0?style=for-the-badge&logo=telegram&logoColor=white)](https://t.me/arranschannel)

## Installation

> There are two ways to install this plugin:
> 1. Import from GitHub (recommended)
> 2. Import from a downloaded file

> Auto-update is disabled by default.
> You can check `Manage Plugins` anytime to see an `Install` button when a new release is available.

<details>
<summary><b>Import from GitHub (recommended)</b></summary>

1. Open `Explore`
2. Tap the `three-dot menu` in the top right corner → select `Manage Sources`
3. Go to `Manage Plugins` → press the `+` button
4. Choose `Import from GitHub` → enter:

Repository URL:
```
arranoust/yomu
```

5. Press `OK`.
Done! Enable the source in the catalog and start reading.

</details>

<details>
<summary><b>Import from local file</b></summary>

1. Download the latest `yomu.jar` from the [Releases](https://github.com/arranoust/yomu/releases) page.
2. Return to the app → open `Explore`
3. Tap the `three-dot menu` in the top right corner → select `Manage Sources`
4. Go to `Manage Plugins` → press the `+` button
5. Choose `Import from local storage` → select the `yomu.jar` file you downloaded.
Done! Enable the source in the catalog and start reading.

</details>

## Build Setup

<details>
<summary><b>Build instructions</b></summary>

This project provides parsers for accessing Indonesian manga content on the web.

### Prerequisites

- Android Studio or IntelliJ IDEA (Community Edition works fine)
- Android SDK 35 or newer (if building without an IDE)
- Java 11 or newer

### Building

On Linux / Unix:
```bash
chmod +x gradlew && ./gradlew jar
```

On Windows:
```cmd
.\gradlew.bat jar
```

Then convert to Android format:
```bash
d8 --release build/libs/plugin.jar --output yomu.jar
```

Or simply run the `buildJar` task directly from Android Studio / IntelliJ IDEA.

</details>

## Request a Source

Open an [Issue](https://github.com/arranoust/yomu/issues/new) with the following:
- **Title**: Source name
- URL
- Language
- NSFW yes/no

## Credits

- Thanks to [KotatsuApp](https://github.com/KotatsuApp) for the core library and parsers.
- Thanks to [Kotatsu Redo Parser](https://github.com/Kotatsu-Redo/kotatsu-parsers-redo) for extension code reference.
- Thanks to [Keiyoushi](https://github.com/Keiyoushi) for extension code reference.

## License

[![GNU GPLv3 Image](https://www.gnu.org/graphics/gplv3-127x51.png)](http://www.gnu.org/licenses/gpl-3.0.en.html)

<div align="left">

You may copy, distribute and modify the software as long as you track changes/dates in source files. Any modifications to or software including (via compiler) GPL-licensed code must also be made available under the GPL along with build & install instructions. See [LICENSE](./LICENSE) for more details.

</div>
