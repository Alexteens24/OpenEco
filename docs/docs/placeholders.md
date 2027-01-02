# Placeholders

Install [PlaceholderAPI](https://placeholderapi.com/) if you want placeholders. OpenEco registers its own expansion automatically when PAPI is present.

All placeholders without a currency suffix target the **default currency** (`currencies.default`). Raw balance placeholders (`_balance`, `_total_supply`, `_treasury_balance`) return plain numbers rounded to the currency's `decimal-digits`.

## Player placeholders

In lazy mode, balance placeholders read loaded accounts directly from memory. If an account is unloaded, the first request starts a background lookup and displays the last available value or a blank until the lookup completes. A confirmed zero balance still displays as zero.

| Placeholder | Result |
|---|---|
| `%openeco_balance%` | Raw balance |
| `%openeco_balance_<currency>%` | Raw balance for the given currency |
| `%openeco_balance_formatted%` | Formatted balance |
| `%openeco_balance_formatted_<currency>%` | Formatted balance for the given currency |
| `%openeco_balance_short%` | Compact formatted balance using `number-format.suffixes` |
| `%openeco_balance_short_<currency>%` | Compact formatted balance for the given currency |
| `%openeco_rank%` | Leaderboard rank (empty if not ranked) |
| `%openeco_rank_<currency>%` | Leaderboard rank within the given currency |
| `%openeco_frozen%` | `true` if account is frozen, `false` otherwise |
| `%openeco_currency_singular%` | Singular currency name |
| `%openeco_currency_singular_<currency>%` | Singular name for the given currency |
| `%openeco_currency_plural%` | Plural currency name |
| `%openeco_currency_plural_<currency>%` | Plural name for the given currency |
| `%openeco_total_supply%` | Total circulating balance of non-system player accounts |
| `%openeco_total_supply_<currency>%` | Total circulating balance for the given currency |
| `%openeco_treasury_balance%` | Balance of the `Server-Treasury` system account |
| `%openeco_treasury_balance_<currency>%` | Treasury balance for the given currency |

## Leaderboard placeholders

| Placeholder | Result |
|---|---|
| `%openeco_top_1_name%` | Name at rank 1 |
| `%openeco_top_1_name_<currency>%` | Name at rank 1 for the given currency |
| `%openeco_top_1_balance%` | Raw balance at rank 1 |
| `%openeco_top_1_balance_<currency>%` | Raw balance at rank 1 for the given currency |
| `%openeco_top_1_balance_formatted%` | Formatted balance at rank 1 |
| `%openeco_top_1_balance_formatted_<currency>%` | Formatted balance at rank 1 for the given currency |
| `%openeco_top_1_balance_short%` | Compact balance at rank 1 |
| `%openeco_top_1_balance_short_<currency>%` | Compact balance at rank 1 for the given currency |
| `%openeco_top_N_name%` | Name at rank N |
| `%openeco_top_N_name_<currency>%` | Name at rank N for the given currency |
| `%openeco_top_N_balance%` | Raw balance at rank N |
| `%openeco_top_N_balance_<currency>%` | Raw balance at rank N for the given currency |
| `%openeco_top_N_balance_formatted%` | Formatted balance at rank N |
| `%openeco_top_N_balance_formatted_<currency>%` | Formatted balance at rank N for the given currency |
| `%openeco_top_N_balance_short%` | Compact balance at rank N |
| `%openeco_top_N_balance_short_<currency>%` | Compact balance at rank N for the given currency |

Replace `N` with the desired rank number (1, 2, 3, …).

## Missing ranks

When a rank does not exist:

- `_name` placeholders return `---`
- Raw balance placeholders (`_balance`) return `0`
- Formatted balance placeholders (`_balance_formatted`) return the formatted value of `0` (e.g. `$0.00` or `0.00` depending on the currency settings)

## Cache behavior

Leaderboard placeholders use the same background-refreshed snapshots as `/baltop`, controlled by `baltop.refresh-interval-seconds` in config. Lower values give fresher data at the cost of more sorting work.

::: tip Reload
Placeholder formatting follows the current currency definitions. After changing `currencies.*`, run `/eco reload` or restart so display names and decimal digits stay in sync.
:::


## Optional payment placeholders

Enable `placeholders.enabled` in OpenEcoEnhancements. The placeholders use the existing `openeco` expansion.

| Placeholder | Value |
|---|---|
| `%openeco_pay_accepting%` | Whether the target's pay toggle accepts incoming payments. A cold lookup may initially return blank. |
| `%openeco_pay_tax_gems%` | Effective tax percentage for gems. |
| `%openeco_pay_max_gems%` | Payment limit for gems. A value of 0 means unlimited. |
| `%openeco_pay_cooldown_remaining%` | Seconds remaining for the current backend, rounded up. |

The three numeric placeholders accept a currency suffix. Without one, they use the default currency.
