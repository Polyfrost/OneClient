## [Unreleased]
- Added links to Discord, the source code, and the issue tracker to the mod's metadata
- Reduced startup time by no longer setting up networking or checking pending mod updates while the game is launching
- Reduced disk reads after launch by checking each mod file once instead of twice
- Reduced memory usage after browsing mods in the bundle manager

## 0.1.0
- First release: keeps the OneClient bundles up to date from inside the game, the same way the OneClient launcher does
- Pick bundles and optional mods on first launch, and change them later in the bundle manager
- Checks the mods you added yourself for updates on Modrinth
- Opens from the PolyPlus main menu, or from a button on the title screen without PolyPlus
- Leaves bundles alone in OneLauncher instances where the launcher already manages them
