## [Unreleased]
- Added links to Discord, the source code, and the issue tracker to the mod's metadata
- Moved network setup and the check of pending mod updates off the launch thread, so they no longer hold up the game's startup
- Reduced disk reads after launch by no longer reading every mod file a second time when nothing changed
- Let the game free the memory of mod icons after browsing the bundle manager

## 0.1.0
- First release: keeps the OneClient bundles up to date from inside the game, the same way the OneClient launcher does
- Pick bundles and optional mods on first launch, and change them later in the bundle manager
- Checks the mods you added yourself for updates on Modrinth
- Opens from the PolyPlus main menu, or from a button on the title screen without PolyPlus
- Leaves bundles alone in OneLauncher instances where the launcher already manages them
