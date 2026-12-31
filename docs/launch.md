# Putting the service online

Follow these steps in order. Everything here is on a free plan: see
[the list with sources](project-plan.md#running-it-for-0). **If any site asks for a payment card, stop.** Never
paste a password or secret into a file in this project, a chat or a screenshot.

You will collect some values on the way. Keep them in a password manager.

## 1. Check the first database file

Open `service/src/main/resources/db/migration/V1__stage_1.sql`. Once it has run online, it must never change:
later changes need a new file, such as `V6__something.sql`. Check these four tables:

| Table | What it holds | Worth checking |
| --- | --- | --- |
| `endpoints` | A developer's server | The names of the columns make sense to you |
| `events` | One webhook, never changed | `body` is raw bytes, because signatures need the exact original |
| `deliveries` | The job of getting one webhook to its server | The four statuses |
| `delivery_attempts` | One try | A try cut off by a crash has no `finished_at` |

## 2. Push to GitHub

```sh
git push -u origin dashboard-implementation
```

Open the project on GitHub and click **Actions**. Wait until **Checks** has a green tick. It takes a few minutes.
If it is red, click it to see which test failed, and fix that before going on.

## 3. Cloudflare: the part that receives webhooks

1. Create a free account at https://dash.cloudflare.com/sign-up and confirm your email address.
2. In a terminal:

   ```sh
   cd worker
   npm ci
   npx wrangler login
   npx wrangler queues create webhook-events
   npx wrangler deploy
   ```

3. The first deploy may ask you to choose a `workers.dev` name. Any free name will do.
4. It prints an address that ends in `.workers.dev`. Keep it: this is your **Worker address**.

It refuses every webhook for now, because it has no secrets yet.

## 4. Neon: the database

1. Create a free account at https://neon.com.
2. Click **New Project**. Give it any name, choose Postgres version **17** and the region
   **AWS Europe (Frankfurt)**. The region cannot be changed later. Click **Create project**.
3. Open **Computes**, click **Edit**, choose a fixed size of **0.25** and save. A bigger size would use up the
   free hours sooner.
4. Click **Connect**. Turn **Connection pooling** off, because the tool that creates the tables needs a direct
   connection.
5. The text it shows is made of these parts:

   ```
   postgresql://neondb_owner:abc123@ep-blue-sun-123.eu-central-1.aws.neon.tech/neondb?sslmode=require
                ^ user       ^ password ^ host, without "-pooler"             ^ database
   ```

   Keep three values:

   - **Database user** and **database password**, as above.
   - **Database address**, with no user or password in it: `jdbc:postgresql://`, then the host, `/`, the database, and `?sslmode=require`. For
     the example: `jdbc:postgresql://ep-blue-sun-123.eu-central-1.aws.neon.tech/neondb?sslmode=require`

## 5. GitHub: sign-in for the online address

Leave your local app as it is, and make a second one:

1. On GitHub, click your picture, **Settings**, **Developer settings**, **OAuth apps**, **New OAuth App**.
2. **Application name:** Webhook reliability service
3. **Homepage URL:** `https://webhook-reliability-service.onrender.com`
4. **Redirect URI** (GitHub used to call it "Authorization callback URL"):
   `https://webhook-reliability-service.onrender.com/login/oauth2/code/github`
5. Click **Register application**, then **Generate a new client secret**. Keep the client ID and the secret.

## 6. Render: the Java service

1. Create a free account at https://render.com by signing in with GitHub. Do not add a payment card. Without
   one, Render can only pause the service, never charge you.
2. Click **New**, then **Blueprint**. Click **Connect** next to this project, and choose the branch
   `dashboard-implementation`. Render reads `render.yaml` and fills in the rest.
3. It asks for six values:

   | Name | Value |
   | --- | --- |
   | `DATABASE_URL` | Your database address from step 4 |
   | `DATABASE_USER` | Your database user |
   | `DATABASE_PASSWORD` | Your database password |
   | `GITHUB_CLIENT_ID` | From step 5 |
   | `GITHUB_CLIENT_SECRET` | From step 5 |
   | `RECEIVE_URL` | Your Worker address from step 3 |

4. Check that the plan says **Free**, then click **Deploy Blueprint**. The first build takes several minutes.
5. The top of the service's page shows its address, which ends in `.onrender.com`. If it is not
   `https://webhook-reliability-service.onrender.com`, correct both addresses in the GitHub app from step 5.

## 7. Connect the two parts

1. In `worker/wrangler.jsonc`, change the address after `"SERVICE_URL"` to your Render address, without a `/`
   at the end. Your own computer keeps using the one in `worker/.dev.vars`.
2. On Render, open the service and click **Environment**. Copy the value of `INGEST_TOKEN`. Then run this in the
   `worker` folder and paste it when asked:

   ```sh
   npx wrangler secret put INGEST_TOKEN
   ```

3. Do the same with `INGEST_KEY_SECRET`:

   ```sh
   npx wrangler secret put INGEST_KEY_SECRET
   ```

4. Send the new address to Cloudflare:

   ```sh
   npx wrangler deploy
   ```

5. Save copies of `INGEST_KEY_SECRET` and `SECRETS_KEY` in your password manager. If the first changes, every
   webhook address stops working. If the second is lost, every saved signing secret is useless.

## 8. Try it before telling anyone

1. Open your Render address. After a quiet time, it takes about 1 to 2 minutes to wake up.
2. Sign in, add a server and click **Run the tests**. The server needs an address on the internet, so `localhost` will not work. Cloudflare's
   free `cloudflared` tool can give your computer one for a while: `cloudflared tunnel --url http://localhost:3000`
3. Start the practice shop with your code, as the page tells you, and click **Check my server**.
4. Send a webhook to the address the page gives you, and see it arrive.
5. Run the tests and read the report.
6. Change one letter near the end of the webhook address and send another. The answer must be `404`.

Then put the online address in the README and in the project's **About** box on GitHub.

## Proof with GitHub

This lets developers prove that a server is theirs without changing its code. The site works without it.

1. Open [this link](https://github.com/settings/apps/new?name=Webhook+reliability+proof&description=Checks+that+a+server+is+yours.+It+can+see+deployment+records%2C+but+not+your+code.&url=https%3A%2F%2Fwebhook-reliability-service.onrender.com&callback_urls%5B%5D=https%3A%2F%2Fwebhook-reliability-service.onrender.com%2Fgithub%2Fcallback&request_oauth_on_install=true&public=true&webhook_active=false&deployments=read). It opens GitHub's form for a new GitHub App, already filled in.
2. Check these:
   - **Callback URL** is `https://webhook-reliability-service.onrender.com/github/callback`
   - **Request user authorization (OAuth) during installation** is ticked
   - **Webhook**, **Active** is not ticked
   - **Repository permissions**, **Deployments** is **Read-only**
   - **Any account** is chosen at the bottom
3. Click **Create GitHub App**. If the name is taken, choose another.
4. The next page shows the **Client ID**. Click **Generate a new client secret** and copy it straight away.
5. The address of that page ends in the app's name, such as `webhook-reliability-proof`.
6. On Render, open the service, click **Environment**, and add all three:

   | Name | Value |
   | --- | --- |
   | `GITHUB_APP_NAME` | The app's name from step 5 |
   | `GITHUB_APP_CLIENT_ID` | From step 4 |
   | `GITHUB_APP_CLIENT_SECRET` | From step 4 |

## Looking after it

- **Something is wrong:** look at **Logs** on Render, and at the Worker's logs on Cloudflare.
- **Free limits:** once a week, look at the usage pages of Render, Neon and Cloudflare.
- **Someone asks to delete their account:** check that the request came from the same GitHub account. Then run
  this in Neon's **SQL Editor**, with their username in place of `octocat`:

  ```sql
  BEGIN;
  DELETE FROM endpoints WHERE user_id = (SELECT id FROM users WHERE github_login = 'octocat');
  DELETE FROM api_keys WHERE user_id = (SELECT id FROM users WHERE github_login = 'octocat');
  DELETE FROM spring_session WHERE principal_name = (SELECT id::text FROM users WHERE github_login = 'octocat');
  DELETE FROM users WHERE github_login = 'octocat';
  COMMIT;
  ```
