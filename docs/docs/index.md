# Welcome to OpenEco

**OpenEco** is a single-server-first economy plugin for Paper and Folia. It keeps account balances in memory for fast local use, persists them through JDBC, and optionally coordinates account handoff when you run multiple backend servers behind a proxy against one shared remote database.

## Quick Navigation

<CardGrid>
  <DocCard title="Features" icon="💰" link="/docs/features" desc="In-memory economy, multi-currency, Vault, PlaceholderAPI, and network handoff." />
  <DocCard title="Installation" icon="📦" link="/docs/installation" desc="Install the JAR, configure storage, and verify your first commands." />
  <DocCard title="Commands" icon="⌨️" link="/docs/commands" desc="Player commands, admin /eco subcommands, and migration tools." />
  <DocCard title="Configuration" icon="⚙️" link="/docs/configuration" desc="Currencies, storage backends, pay rules, and messages." />
  <DocCard title="Migration" icon="🔄" link="/docs/migration" desc="Import from other economy plugins or move between storage backends." />
  <DocCard title="Addon API" icon="🔌" link="/docs/api" desc="Integrate with OpenEco directly from your own Bukkit plugin." />
</CardGrid>

## Why OpenEco?

Most economy plugins optimize for one of two extremes: a lightweight in-memory layer with minimal persistence, or a database-heavy design that trades latency for distribution. OpenEco targets the middle ground that fits most Paper servers:

- **Fast local reads and writes** through an in-memory account registry.
- **Reliable persistence** via SQLite, H2, MySQL, MariaDB, or PostgreSQL.
- **Optional proxy-assisted handoff** when you need player transfers across backends — not real-time global replication.

If you need a distributed ledger or live balance broadcasts to every backend, OpenEco is not the right tool. See the [Production guide](/docs/production) for fit guidance.

## Requirements

- Paper or Folia with Java 25 plugin support
- Java 25
- [Vault](https://www.spigotmc.org/resources/vault.34315/) or [VaultUnlocked](https://github.com/TheNewEconomy/VaultUnlocked)
- [PlaceholderAPI](https://placeholderapi.com/) (optional)
