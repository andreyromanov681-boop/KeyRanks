# KeyRanks

Plugin for Purpur/Paper 1.21.x, Java 21. LuckPerms is required at runtime for rank changes (declared as soft dependency).

## Build
`mvn clean package`

GitHub Actions builds the plugin on every push and pull request to `main`. Download the compiled `KeyRanks.jar` from the successful workflow run under **Actions → Build KeyRanks → Artifacts**.

## Commands
- `/key <key>` or `/key redeem <key>`
- `/key add <player> <key> <rank> [7d|30d|12h|-1]`
- `/key off`
- `/key remove <player>`
- `/key list`
- `/key history <player>`
- `/key reload`
- `/key blacklist add <player> [reason] [7d|30d|-1]`
- `/key blacklist remove <player>`
- `/key blacklist list`
- `/key blacklist check <player>`

Permissions: `key.use`, `key.curator`, `key.admin`.

Data files: `keys.yml`, `blacklist.yml`; logs: `logs/keyranks.log`.
