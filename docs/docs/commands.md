# Commands

Core commands are registered through Paper's Brigadier command API at startup; the `commands` section of `config.yml` can disable any of them or change its name and aliases (restart required, see [Configuration](/docs/configuration)). The names below are the defaults. Tab-completion suggests subcommands and arguments you have permission for.

## Player commands

<CommandRow commands="/balance [player] [currency]" aliases="bal, money" permission="openeco.command.balance">
Check your or another player's balance. Without `openeco.command.balance.others`, standard players can still check their own balance in another currency using <code>/balance [currency]</code>.
</CommandRow>

<CommandRow commands="/baltop [page] [currency]" aliases="balancetop, moneytop" permission="openeco.command.baltop">
View the richest players. Supports pagination and an optional currency filter. Results refresh in the background every `baltop.refresh-interval-seconds` while changes are pending. Accounts listed in `baltop.excluded-accounts` are omitted.
</CommandRow>

<CommandRow commands="/pay <player> <amount> [currency]" permission="openeco.command.pay">
Send money to another player. Amounts accept configured suffixes from `number-format.suffixes` (e.g. `1.5k`, `2m`). Respects pay cooldown, transfer tax (burned or routed to the treasury account), confirmation threshold, and minimum and maximum payment amounts from the config (including optional <code>pay.per-currency.&lt;id&gt;</code> overrides). Payments at or above the effective `confirm-above` show a clickable confirm button first; running the same command again within `pay.confirm-timeout-seconds` confirms as well. Players who disabled incoming payments with `/paytoggle` reject `/pay` unless the sender has `openeco.command.pay.bypass-toggle`.
</CommandRow>

<CommandRow commands="/paytoggle [on|off]" permission="openeco.command.paytoggle">
Toggle whether you accept incoming `/pay` payments. Use `/paytoggle on` to accept payments, `/paytoggle off` to block them, or `/paytoggle` with no arguments to flip your current setting. This setting is persisted across restarts and shared databases; admin commands such as `/eco give`, Vault deposits, and direct transfers are unaffected.
</CommandRow>

<CommandRow commands="/history [self|player] [page] [currency]" aliases="txhistory, ecohistory" permission="openeco.command.history">
View transaction history. Defaults to your own account. With `openeco.command.history.others`, specify another player. Supports pagination and optional currency filter. Note: page number and currency can be provided in any order.
</CommandRow>

::: tip Menus on 1.21.7+
On servers with the Paper Dialog API (Paper/Folia 1.21.7+), `/balance`, `/baltop`, `/history`, and the `/pay` confirmation render as native in-game menus; their buttons re-run the same namespaced commands, so permissions and currency rules are unchanged. Older servers and console senders keep the chat output, with clickable Prev/Next page links. Set `ui.dialogs.enabled: false` in `config.yml` to use chat everywhere.
:::

## Admin commands — `/eco`

All `/eco` subcommands require their individual permission node (or `openeco.admin`).

<CommandRow commands="/eco give <player> <amount> [currency]" permission="openeco.command.eco.give">
Give money to a player. Fires balance change events and records history.
</CommandRow>

<CommandRow commands="/eco take <player> <amount> [currency]" permission="openeco.command.eco.take">
Take money from a player. Fails if the player has insufficient funds.
</CommandRow>

<CommandRow commands="/eco set <player> <amount> [currency]" permission="openeco.command.eco.set">
Set a player's balance to an exact amount.
</CommandRow>

<CommandRow commands="/eco reset <player> [currency]" permission="openeco.command.eco.reset">
Reset a player's balance to the configured starting balance for the currency.
</CommandRow>

<CommandRow commands="/eco delete <player>" permission="openeco.command.eco.delete">
Delete a player's account and that account's transaction history. This cannot be undone.
</CommandRow>

<CommandRow commands="/eco freeze <player>" permission="openeco.command.eco.freeze">
Freeze an account. Frozen accounts cannot deposit, withdraw, pay, or receive payments.
</CommandRow>

<CommandRow commands="/eco unfreeze <player>" permission="openeco.command.eco.unfreeze">
Unfreeze a previously frozen account.
</CommandRow>

<CommandRow commands="/eco rename <player> <newname>" permission="openeco.command.eco.rename">
Rename an account's display name. Names must be unique (case-insensitive) and 16 characters or fewer.
</CommandRow>

<CommandRow commands="/eco info <player>" permission="openeco.command.eco.info">
Show detailed account information: UUID, system flag, frozen state, `/paytoggle` status (`Accepting /pay`), last seen timestamp, total transactions, and balances across all configured currencies.
</CommandRow>

<CommandRow commands="/eco supply [currency]" permission="openeco.command.eco.supply">
Show the circulating supply held by non-system player accounts (and the treasury balance separately when treasury routing is enabled).
</CommandRow>

<CommandRow commands="/eco config check" permission="openeco.command.eco.config.check">
Check the file on disk and report errors, warnings and settings that need a restart. The check leaves the file and running server untouched.
</CommandRow>

<CommandRow commands="/eco reload" permission="openeco.command.eco.reload">
Validate the proposed settings and apply live changes. Only tasks whose schedules change are replaced.
</CommandRow>

::: tip Alias
`/economy` is an alias for `/eco`.
:::

::: tip Treasury account
The account named by `pay.treasury-account-name` is a system account. It does not appear in `/baltop` or tab completion, and `/eco delete`, `/eco freeze`, `/eco unfreeze`, and `/eco rename` refuse to modify it. `/eco give`, `/eco take`, and `/eco set` still work if you need to adjust it manually.
:::

## Migration command

<CommandRow commands="/openecomigrate" permission="openeco.migrator.admin">
Import economy data from another plugin or migrate between storage backends.

Usage: <code>/openecomigrate &lt;source&gt; [--scan] [--dry-run] [--overwrite]</code>

Economy plugin import requires the **OpenEcoMigrator** addon. Storage migration is built into the core JAR.
</CommandRow>

## Addon commands

### OpenEcoEnhancements

<CommandRow commands="/exchange" permission="openeco.enhancements.exchange">
Exchange one currency for another at a configured rate. The amount received after fees rounds down to the target currency’s precision. If it rounds to zero, the exchange is rejected before any debit. Usage: <code>/exchange &lt;amount&gt; &lt;from&gt; &lt;to&gt;</code>
</CommandRow>

### OpenEco Proxy (Velocity)

<CommandRow commands="/ecosync" permission="openeco.admin.sync">
Manually force a flush-then-refresh cycle for an online player on the proxy network. Usage: <code>/ecosync &lt;player&gt;</code>

Useful after direct database edits or when debugging a suspected stale balance.
</CommandRow>

## What `/eco reload` does

OpenEco checks both the proposed file and the settings that can take effect immediately. An invalid configuration leaves the previous settings active. Storage, commands, cross-server enabled/write mode, account loading mode and lazy cache enablement stay at their running values until restart.

Back up your data before changing currency IDs, the default currency or precision. Reload rejects currency removals, default currency changes and reductions in precision. A restart alone does not convert balances.

## OpenEco 1.9 commands

| Plugin | Command | Use |
|---|---|---|
| Core | `/eco config diff` | Compare the configuration on disk with the running settings. See what applies live, what needs a restart and whether shorter retention may prune history. |
| Core | `/paytoggle status` | Check whether you accept incoming payments. |
| Core | `/eco delete <player>` | Review the account and confirm its deletion within 30 seconds in game. Console and RCON can opt into confirmation. |
| Enhancements | `/wallet [page]` | View balances across configured currencies. |
| Enhancements | `/paypreview <player> <amount> [currency]` | Estimate the payment and its tax. Run the regular pay command to send money. |
| Enhancements | `/payrules [currency]` | View effective limits, tax, destination and cooldown for one currency. |
| Enhancements | `/transactions self gems --type pay_received --since 7d` | Filter your history. Use `--all-currencies` to include every currency. Console must specify a player. |
| Enhancements | `/ecoadjust give Linh 50 gems --reason Order 438 refund` | Record a reason on a give, take, set or reset. Use no amount with reset. People who can view the account's history can also read the reason. |
| Migrator | `/currencyaudit <old_id> <new_id>` | Report stored balances, history and conflicts before a currency ID change. |

Enable addon commands individually in their addon configuration. The matching permission nodes are listed in [Permissions](/docs/permissions).
