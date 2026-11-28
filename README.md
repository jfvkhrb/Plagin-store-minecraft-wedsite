# VaultStore — Paper 1.21.11

A small authenticated HTTP API plugin that connects the website checkout to the server's Vault Economy. The Minecraft server remains authoritative for all prices, balances and delivery commands.

## What it provides

- `GET /catalog` — ranks, coin packs, crate keys and kits with server-configured prices.
- `GET /ranks` — rank catalogue only (compatibility route).
- `POST /balance` — reads the player's Vault balance.
- `POST /purchase` — checks the server-side price and balance, withdraws Vault money, then runs the configured console delivery commands.
- Bearer-token authentication, request-size limits, input validation, serialized purchases and persisted order IDs to reject duplicate orders.
- The plugin has no admin wallet or website-side price editor. You control products and prices in `plugins/VaultStore/config.yml` on your own server.

## Build the JAR

This project requires Java 21 and Gradle 8.14.3+.

```bash
gradle clean build
```

The plugin JAR is created at `build/libs/VaultStore-1.0.0.jar`.

There is also a GitHub Actions workflow at `.github/workflows/build.yml`. Push this project to GitHub and run the **Build VaultStore Plugin** workflow; download the `VaultStore-Plugin` artifact from the workflow run. The ZIP you received is the source/build project, not a precompiled JAR.

## Install on Paper 1.21.11

1. Install Vault and a Vault-compatible Economy provider (for example EssentialsX Economy).
2. Install LuckPerms if you want the sample rank commands to work.
3. Install the key and kit plugins that match the commands in your config (the examples use ExcellentCrates and a `kit` command).
4. Build/download the JAR and put it in `plugins/`.
5. Start the server once, then stop it and edit `plugins/VaultStore/config.yml`.
6. Set `api.token` to a unique random secret of at least 32 characters. Set prices, group names and delivery commands to your real server setup.
7. Restart the server. Check the console for `VaultStore API listening...`.

## Website connection

The API binds to `127.0.0.1:8765` by default. Keep it private. Put an HTTPS reverse proxy or a Cloudflare Tunnel in front of this local port, and set the public HTTPS base URL in Vercel:

- `VAULT_PLUGIN_URL=https://your-api.example.com`
- `VAULT_API_TOKEN=<the exact same token as config.yml>`

The Vercel URL must reach the Minecraft host through your HTTPS proxy/tunnel. Do not expose port 8765 directly to the public internet. If your game host does not allow a tunnel or reverse proxy, you will need a small VPS/API relay that can securely reach the plugin.

## Product configuration

Prices are Vault currency units, not real-money prices. Every product key must match the key in the website catalogue. The defaults are examples; change every price, group and command for your server.

Supported command placeholder:

- `{player}` — validated Minecraft username.

Commands run as the server console, without a leading slash. For ranks, quantity is restricted to one. For coin packs, keys and kits, the configured command list is run once per purchased pack, so buying quantity 2 grants two packs. Change LuckPerms group names to the groups you actually use. For crate keys and kits, change commands to match the plugins installed on your server.

## Important limitations / production notes

- The plugin can only execute the commands you configure; it does not assume which crate or kit plugin your server uses.
- The example `coins` products spend Vault currency and then grant the configured coin pack. This is intentional only if your server uses a separate reward currency or you want that behavior; otherwise edit/remove these products to avoid confusing players.
- A failed delivery triggers a Vault refund. If a delivery command partially succeeds before a later command fails, staff should inspect the order and player inventory because command side effects cannot always be rolled back.
- The order ledger is stored in `plugins/VaultStore/orders.yml`. Back it up with your server.
- Test with a non-admin test account and low prices before opening the shop to players.
