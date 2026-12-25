# GlobalShop

GlobalShop is a player-run marketplace for Minecraft servers running Paper. A player can list the stack in their main hand, log off, and let someone else buy it later. Everything happens in an inventory menu, with chat used for prices, search terms, and custom quantities. Money comes from the server's existing Vault economy.

I built it with anarchy servers in mind, especially servers where items can stack past their usual limits. If a player lists 99 totems, the market keeps all 99 and preserves their item data. A purchase goes through only when the buyer has enough money and the entire order fits in their inventory.

## Install

1. Download `GlobalShop-1.0.3.jar` from [Releases](../../releases/latest) and put it in `plugins/`.
2. Install [Vault](https://github.com/MilkBowl/Vault/releases) and an economy plugin that registers a Vault Economy provider. EssentialsX Economy was used on the test server.
3. Start Paper and run `/gs` in-game. The first start creates `plugins/GlobalShop/config.yml` and a SQLite database. The menus and messages default to Simplified Chinese, and their text can be edited in the config.

The plugin targets the Paper 1.21.11 API and was tested on Paper 1.21.11 and Paper 26.4.1 Beta 90. Run the server with the Java version required by your Paper build. Paper 26.4.1 uses Java 25. See [Paper's Java requirements](https://docs.papermc.io/paper/getting-started/).

## Using the shop

| Command | What it opens or does |
| --- | --- |
| `/gs` | Open the main menu. |
| `/gs browse` | Browse listings. Search by item name, material, lore, or seller. |
| `/gs sell` | List the entire main-hand stack. Enter a **per-item** price in chat. |
| `/gs me` | View your statistics and listings, change a price, or take down a listing. |
| `/gs help` | Show the player commands. |

For example, if you're holding 32 diamonds and enter `12.50`, a buyer pays 12.50 per diamond. They can buy one, enter a quantity, or buy all 32 if those options are enabled. Taking a listing down returns the remaining items to your inventory. Enter `can` or `cancel` to leave any shop chat prompt. Both are case-insensitive.

The default alias is `/gshop`. If another plugin owns `/gs`, GlobalShop logs the conflict and remains available through `/globalshop:gs`. You can change `command.main` in the config and restart Paper to choose a different label.

## Running it on your server

| Permission | Default | Access |
| --- | --- | --- |
| `globalshop.use` | Everyone | Open the shop, browse, and buy. |
| `globalshop.sell` | Everyone | List items and manage your own listings. |
| `globalshop.admin` | Operators | Reload settings, view totals, and review interrupted transactions. |
| `globalshop.bypass` | Operators | Skip the listing cooldown. |

The [config](src/main/resources/config.yml) covers command labels, menus, a material blacklist, listing cooldown, search fields, price and quantity limits, and an optional transaction fee. The fee defaults to zero. `/gs admin reload` applies settings such as text, limits, and fees. Restart Paper after changing the command registration or database connection settings.

### Oversized stacks

GlobalShop stores the actual count separately from the item itself. Enchantments, custom names, lore, and other components stay with the item. The buyer's inventory is checked slot by slot, including room in existing matching stacks. A 99-item order takes one empty slot if the item can stack to 99, or two slots at a cap of 64. If the item stacks to one and the player has insufficient room, the purchase is refused before the player is charged.

Review `overstack.max-stack-amount` for the listing limit and `overstack.split-delivery` to allow or prevent splitting. Use `overstack.delivery-stack-limit` only when your server can write and reload items at that stack size. It defaults to `0`, which uses the item's and inventory's reported limits.

### Payouts and persistence

SQLite is the default and its JDBC driver is bundled. The database lives at `plugins/GlobalShop/globalshop.db`. For MySQL 8+, create a database and set `database.mysql.enabled: true` along with its connection settings. Paper resolves MySQL Connector/J as a separate library on first start. The integration tests use SQLite.

Once a sale is committed, GlobalShop attempts a Vault deposit even if the seller is offline. If the provider rejects the deposit, the amount is stored as a pending payout and retried when the seller joins, if join retries are enabled. `/gs admin stats` shows the transaction count, total volume, fees, and pending payouts. Back up the shop database, player data, and economy data together.

Vault, player inventory saves, and SQL each commit separately. GlobalShop records transaction stages and compensates for failures it can verify. If the server stops while Vault is processing money, the plugin holds that operation for review so it cannot accidentally send the same payment twice. Run `/gs admin status` and compare the operation UUID and amount with your economy logs before resolving it.

| Finding | Admin command |
| --- | --- |
| The buyer was charged for an interrupted purchase. | `/gs admin debit <UUID> charged` queues a refund. |
| The buyer was never charged. | `/gs admin debit <UUID> uncharged` releases the reservation. |
| An uncertain payout already reached the recipient. | `/gs admin payout <UUID> paid` marks it paid. |
| An uncertain payout definitely did not go through. | `/gs admin payout <UUID> retry` puts it back in the queue. |
| A known pending payout is ready for another attempt. | `/gs admin payout <UUID> attempt` runs another attempt. |
| An interrupted inventory change was fully applied or restored. | `/gs admin inventory <UUID> applied` or `/gs admin inventory <UUID> restored`, as appropriate. |

## Build from source

You'll need JDK 21 and the included Gradle Wrapper. The build runs the test suite and writes the plugin JAR to `build/libs/`.

```bash
./gradlew clean build
```

On Windows, run `.\gradlew.bat clean build`. The wrapper defaults to a Huawei Cloud mirror and checks the distribution against a pinned SHA-256. If the mirror is unreachable, change `distributionUrl` in `gradle/wrapper/gradle-wrapper.properties` to `https\://services.gradle.org/distributions/gradle-9.3.1-bin.zip`. Pass `-PofficialRepos=true` to resolve the ordinary Maven dependencies directly from Maven Central. Paper API and Vault API are resolved from Paper's Maven repository and JitPack respectively.

Maintained by [zhangyuhexht](https://github.com/zhangyuhexht).
