<a href="https://www.soklet.com/docs/toystore-app">
    <picture>
        <source media="(prefers-color-scheme: dark)" srcset="https://cdn.soklet.com/soklet-gh-logo-dark-v2.png">
        <img alt="Soklet" src="https://cdn.soklet.com/soklet-gh-logo-light-v2.png" width="300" height="101">
    </picture>
</a>

### Soklet Toy Store App

This local demo illustrates features you might use in a production backend with [Soklet](https://www.soklet.com) (a virtual-threaded Java HTTP + SSE server with zero dependencies). It seeds public login credentials and includes an example private signing key, so it must not be deployed unchanged.

Feature highlights include:

* Argon2id password hashing, Ed25519-signed demo tokens, and MCP OAuth via [Revetsec](https://revetsec.com)
* Role-based authorization
* Dependency injection via [Google Guice](https://github.com/google/guice)
* Relational database integration and [transaction outcomes](https://pyranid.com/docs/transactions#obtaining-a-transaction-outcome) via Pyranid
* Context-awareness via [ScopedValue (JEP 506)](https://openjdk.org/jeps/506)
* Internationalization via [Lokalized](https://www.lokalized.com) and the JDK
* JSON requests/responses via [Gson](https://github.com/google/gson)
* HTTP response streaming for large or incremental exports
* Server-Sent Events (SSE) and Model Context Protocol (MCP)
* Logging via [SLF4J](https://slf4j.org/) / [Logback](https://logback.qos.ch/)
* Automated unit and integration tests via [JUnit](https://junit.org)
* Ability to run in [Docker](https://www.docker.com/)

The app also includes a web frontend which makes it easy to kick the tires:

![Toy Store App demo](https://cdn.soklet.com/soklet-toy-store-demo.gif)

If you'd like fewer moving parts, [a single-file "barebones" example is also available](https://github.com/soklet/barebones-app).

**Note: this README provides a high-level overview of the Toy Store App.**<br/>
**For details, please refer to the official documentation at [https://www.soklet.com/docs/toystore-app](https://www.soklet.com/docs/toystore-app).**

### Build and Run

This checkout uses Soklet 4.1.0 and Revetsec 1.1.0. Maven resolves the versions declared in [pom.xml](pom.xml).

Clone the repository and enter its working directory.

```shell
% git clone https://github.com/soklet/toystore-app.git
% cd toystore-app
```

#### With Docker

[Docker](https://www.docker.com) builds and runs the demo in a Java 25 container. Maven resolves Soklet and the demo's other dependencies inside the build container.

The [Dockerfile](docker/Dockerfile) uses the dependency versions from this checkout.

The multi-stage Dockerfile illustrates container packaging. Keep the documented loopback-only port publication for this demo; replace its credentials and signing key and provide TLS before adapting it for an external deployment.

##### **Build**

```shell
% docker build . --file docker/Dockerfile --tag soklet/toystore
```

##### **Run**

```shell
# Press Ctrl+C to stop the interactive container session
% docker run -e TOYSTORE_ENVIRONMENT="local" -p 127.0.0.1:8080:8080 -p 127.0.0.1:8081:8081 -p 127.0.0.1:8082:8082 soklet/toystore
```

This starts the regular HTTP API on port `8080`, the SSE server on `8081`, and the MCP server on `8082`.
The example publishes these demo services only to the host's loopback interface.
The `/metrics` endpoint requires an administrator API bearer token, including
for Prometheus scraping.
Natively, all three demo listeners bind `127.0.0.1`. Inside Docker they bind
`0.0.0.0` so the documented loopback-only port publication can reach them.
`TOYSTORE_HTTP_HOST`, `TOYSTORE_SSE_HOST`, and `TOYSTORE_MCP_HOST` can override
their respective bind addresses. Keep the published demo ports on loopback:
the app seeds known login credentials and uses a checked-in example signing key.

The Docker image sets `TOYSTORE_RUNNING_IN_DOCKER=true`. Its container-wide MCP
bind makes the published MCP port reachable; it does not disable Host validation.
`TOYSTORE_MCP_ALLOWED_HOSTS` supplies comma-separated hostnames/IP literals,
without schemes, paths, ports, or wildcards; its default is `localhost,127.0.0.1`.
Blank values and empty entries are rejected.

For a deployment using a different external hostname, explicitly set e.g.
`TOYSTORE_MCP_ALLOWED_HOSTS=mcp.example.com`. An explicitly allowlisted hostname
accepts any valid port or an omitted port, including the default `localhost`
and `127.0.0.1` entries. This lets a reverse proxy preserve its public Host
authority even when that port differs from the MCP listener. Automatic loopback
aliases retain the listener-port check; forwarded headers cannot authorize an
unlisted hostname.
Keep bearer authentication and the existing Origin policy in place, and use
TLS and deployment-managed secrets before exposing the demo beyond localhost.
Host validation checks the authority supplied in the HTTP request, not the
client's network address. A remote client can send an allowed Host header;
the allowlist is not a network access control. This demo also publishes its
default login credentials. Keep all three published ports on loopback for
local use, and replace demo credentials/secrets before any external deployment.
Use a current Docker Engine: [Docker documents](https://docs.docker.com/engine/network/port-publishing/)
a same-L2 localhost-publication limitation in versions older than 28.0.0.

With the documented container running, the opt-in host-to-container regression
test authenticates, mints an MCP token, discovers and invokes through both
allowed authorities, verifies explicitly allowed hosts with different or omitted
ports, and checks rejected hostnames plus missing credentials:

```shell
% docker_smoke_reports=$(mktemp -d)
% TOYSTORE_DOCKER_SMOKE=true mvn -Dtest=ToyStoreMcpDockerSmokeTests -Dsurefire.reportsDirectory="$docker_smoke_reports" test && java scripts/VerifyDockerSmokeReport.java "$docker_smoke_reports/TEST-com.soklet.toystore.mcp.ToyStoreMcpDockerSmokeTests.xml"
```

If another local service already uses HTTP port `8080`, publish the container's
HTTP port on a free loopback port and tell the smoke test which host port to use:

```shell
% docker run -e TOYSTORE_ENVIRONMENT="local" -p 127.0.0.1:18080:8080 -p 127.0.0.1:8081:8081 -p 127.0.0.1:8082:8082 soklet/toystore
# In another terminal:
% docker_smoke_reports=$(mktemp -d)
% TOYSTORE_DOCKER_SMOKE=true TOYSTORE_DOCKER_SMOKE_HTTP_PORT=18080 mvn -Dtest=ToyStoreMcpDockerSmokeTests -Dsurefire.reportsDirectory="$docker_smoke_reports" test && java scripts/VerifyDockerSmokeReport.java "$docker_smoke_reports/TEST-com.soklet.toystore.mcp.ToyStoreMcpDockerSmokeTests.xml"
```

The optional `TOYSTORE_DOCKER_SMOKE_HTTP_PORT` changes only the test's HTTP
authentication/token-minting port; the host remains `127.0.0.1`. It defaults to
`8080` and accepts only decimal integers `1` through `65535`, without leading
zeroes, signs, or whitespace. Keep MCP published on `8082`, the smoke test's
fixed MCP connection port; the override does not change its MCP requests or
Host allowlist checks.

Run this command on the Docker host with Java 25 and Maven. It uses only the
local demo credentials, does not print tokens, and does not run during the
ordinary unit suite unless explicitly enabled. The flag is exactly lowercase
`true`. Use a fresh report directory for every attempt; never reuse an earlier
successful report. The smoke check requires both Maven success and the verifier's
`PASS`: exactly this class and method, one executed test, zero skips, failures,
or errors. A skipped check is a failed smoke procedure, even if Maven exits zero.
The verifier reads only the bounded local report and rejects external XML
entities/DTDs.

The verifier's synthetic positive/negative cases need no running container:

```shell
% java scripts/VerifyDockerSmokeReport.java --self-test
```

##### **Test**

```shell
% curl -i 'http://localhost:8080/'
HTTP/1.1 200 OK
Content-Type: text/html; charset=UTF-8
...

<!DOCTYPE html>
...
```

#### Without Docker

The Toy Store App requires [Apache Maven](https://maven.apache.org/) (you can skip Maven if you prefer to run directly through your IDE) and JDK 25+. If you need a JDK, [Amazon Corretto](https://aws.amazon.com/corretto/) is a free-to-use-commercially, production-ready distribution of [OpenJDK](https://openjdk.org/) that includes long-term support.

##### **Build**

```shell
% mvn compile
```

##### **Run**

```shell
% TOYSTORE_ENVIRONMENT="local" MAVEN_OPTS="--sun-misc-unsafe-memory-access=allow --enable-native-access=ALL-UNNAMED --add-opens java.base/java.time=ALL-UNNAMED --add-opens java.base/java.util=ALL-UNNAMED --add-opens java.base/java.lang=ALL-UNNAMED" mvn -e exec:java -Dexec.mainClass="com.soklet.toystore.App"
```

The application owns console interaction. Outside Docker, a native console
allows Enter or end-of-input to finish a scoped `Soklet.run` and join shutdown.
Without a native console, including redirected input or an IDE pane where
`System.console()` is null, it waits for JVM shutdown. Soklet installs no input
listener of its own.

### API Demonstration

Here we demonstrate how a client might interact with the Toy Store App.

#### Authenticate

Given an email address and password, return account information and a signed [JWT](https://www.soklet.com/docs/toystore-app#access-token-handling). Sign in again to replace tokens issued by an earlier build of this demo.

We specify `Accept-Language` and `Time-Zone` headers so the server knows how to provide "friendly" localized descriptions in the unauthenticated response.

```shell
 % curl -i -X POST 'http://localhost:8080/accounts/authenticate' \
   -d '{"emailAddress": "admin@soklet.com", "password": "administrator-password"}' \
   -H "Content-Type: application/json" \
   -H "Accept-Language: en-US" \
   -H "Time-Zone: America/New_York"
HTTP/1.1 200 OK
Content-Length: 640
Content-Type: application/json;charset=UTF-8
Date: Sun, 09 Jun 2024 13:25:27 GMT

{
  "authenticationToken": "eyJhbG...c76fxc",
  "account": {
    "accountId": "08d0ba3e-b19c-4317-a146-583860fcb5fd",
    "roleId": "ADMINISTRATOR",
    "name": "Example Administrator",
    "emailAddress": "admin@soklet.com",
    "timeZone": "America/New_York",
    "timeZoneDescription": "Eastern Time",
    "locale": "en-US",
    "localeDescription": "English (United States)",
    "createdAt": "2024-06-09T13:25:27.038870Z",
    "createdAtDescription": "Jun 9, 2024, 9:25 AM"
  }
}
```

#### Create Toy

Now that we have an authentication token, add a toy to our database.

Because the server knows which account is making the request, the data in the response is formatted according to the account's preferred locale and timezone (here, `en-US` and `America/New_York`).

```shell
# The string preserves the exact decimal amount. Prices must fit the currency
# precision (for example, JPY uses zero decimal places and KWD uses three).
% curl -i -X POST 'http://localhost:8080/toys' \
  -d '{"name": "Test", "price": "1234.5", "currency": "GBP"}' \
  -H "Content-Type: application/json" \
  -H "Authorization: Bearer eyJhbG...c76fxc"
HTTP/1.1 200 OK
Content-Length: 351
Content-Type: application/json;charset=UTF-8
Date: Sun, 09 Jun 2024 13:44:26 GMT

{
  "toy": {
    "toyId": "9bd5ea4d-ebd1-47f7-a8b4-0531b8655e5d",
    "name": "Test",
    "price": 1234.50,
    "priceDescription": "£1,234.50",
    "currencyCode": "GBP",
    "currencySymbol": "£",
    "currencyDescription": "British Pound",
    "createdAt": "2024-06-09T13:44:26.388364Z",
    "createdAtDescription": "Jun 9, 2024, 9:44 AM"
  }
}
```

#### Purchase Toy

Let's purchase the toy that was just added.

```shell
 % curl -i -X POST 'http://localhost:8080/toys/9bd5ea4d-ebd1-47f7-a8b4-0531b8655e5d/purchase' \
  -d '{"creditCardNumber": "4111111111111111", "creditCardExpiration": "2028-03"}' \
  -H "Content-Type: application/json" \
  -H "Authorization: Bearer eyJhbG...c76fxc"
HTTP/1.1 200 OK
Content-Length: 523
Content-Type: application/json;charset=UTF-8
Date: Sun, 09 Jun 2024 14:12:08 GMT

{
  "purchase": {
    "purchaseId": "9bd5ea4d-ebd1-47f7-a8b4-0531b8655e5d",
    "accountId": "08d0ba3e-b19c-4317-a146-583860fcb5fd",
    "toyId": "9bd5ea4d-ebd1-47f7-a8b4-0531b8655e5d",
    "price": 1234.50,
    "priceDescription": "£1,234.50",
    "currencyCode": "GBP",
    "currencySymbol": "£",
    "currencyDescription": "British Pound",
    "creditCardTransactionId": "72534075-d572-49fd-ae48-6c9644136e70",
    "createdAt": "2024-06-09T14:12:08.100101Z",
    "createdAtDescription": "Jun 9, 2024, 10:12 AM"
  }
}
```

#### Internationalization (i18n)

Unauthenticated requests use `Accept-Language` and `Time-Zone` headers; authenticated requests use the account's locale and time zone. The example below assumes the account is configured for `pt-BR` (Brazilian Portuguese) and `America/Sao_Paulo` (São Paulo time, UTC-03:00).

```shell
% curl -i -X POST 'http://localhost:8080/toys' \
  -d '{"name": "Bola de futebol", "price": "50", "currency": "BRL"}' \
  -H "Content-Type: application/json" \
  -H "Authorization: Bearer eyJhbG...c76fxc"
HTTP/1.1 200 OK
Content-Length: 362
Content-Type: application/json;charset=UTF-8
Date: Sun, 09 Jun 2024 14:03:49 GMT

{
  "toy": {
    "toyId": "3c7c179a-a824-4026-b00c-811710192ff2",
    "name": "Bola de futebol",
    "price": 50.00,
    "priceDescription": "R$ 50,00",
    "currencyCode": "BRL",
    "currencySymbol": "R$",
    "currencyDescription": "Real brasileiro",
    "createdAt": "2024-06-09T14:03:49.748571Z",
    "createdAtDescription": "9 de jun. de 2024 11:03"
  }
}
```

Error messages are localized as well.  Here we supply a negative `price` and forget to specify a `currency`.

```shell
% curl -i -X POST 'http://localhost:8080/toys' \
  -d '{"name": "Bola de futebol", "price": "-50"}' \
  -H "Content-Type: application/json" \
  -H "Authorization: Bearer eyJhbG...c76fxc"
HTTP/1.1 422 Unprocessable Content
Content-Length: 261
Content-Type: application/json;charset=UTF-8
Date: Sun, 09 Jun 2024 14:45:17 GMT

{
  "summary": "O preço não pode ser negativo. A moeda é obrigatória.",
  "generalErrors": [],
  "fieldErrors": {
    "price": [
      "O preço não pode ser negativo."
    ],
    "currency": [
      "A moeda é obrigatória."
    ]
  },
  "metadata": {}
}
```

#### Streaming Toy Export

The Toy Store App includes an authenticated streaming export endpoint at `/toys/export.ndjson`.  It writes one compact JSON toy per line using Soklet's `MarshaledResponse.stream(...)` API.

This is different from Server-Sent Events: it is a single HTTP response on the regular API port, useful for exports where clients can process each item as it arrives.

```shell
% curl -N 'http://localhost:8080/toys/export.ndjson?query=Test' \
  -H "Authorization: Bearer eyJhbG...c76fxc"
{"toyId":"9bd5ea4d-ebd1-47f7-a8b4-0531b8655e5d","name":"Test","price":1234.50,"priceDescription":"£1,234.50","currencyCode":"GBP","currencySymbol":"£","currencyDescription":"British Pound","createdAt":"2024-06-09T13:44:26.388364Z","createdAtDescription":"Jun 9, 2024, 9:44 AM"}
```

#### Server-Sent Events

Clients can listen on `/toys/event-source` for toy-related Server-Sent Events. The demo broadcasts locally after committing each change. The [website guide](https://www.soklet.com/docs/toystore-app#postgre-sql-notifications-for-multiple-instances) covers using Pyranid's PostgreSQL notifications with multiple instances.

Note that the standard Toy Store plumbing - authentication/authorization, transactions, etc. - automatically applies as you would expect for SSE Event Sources.

The browser's `EventSource` constructor offers no custom header option. The app issues a short-lived token with the `sse` audience, which the client passes as a query parameter only to the SSE handshake.

First, we ask for a short-lived, cryptographically-signed SSE access token for the authenticated account:

```shell
% curl -i -X POST 'http://localhost:8080/accounts/sse-access-token' \
  -H "Authorization: Bearer eyJhbG...c76fxc"
HTTP/1.1 200 OK
Content-Length: 351
Content-Type: application/json;charset=UTF-8
Date: Sun, 09 Jun 2024 13:44:26 GMT

{
  "accessToken": "eyJ...KDA"
}
```

In-browser, you'd use a standard JS [`Event Source`](https://html.spec.whatwg.org/multipage/server-sent-events.html#eventsource) to subscribe to Server-Sent Events.

Use `curl -N` to display SSE frames as they arrive.

```shell
% curl -i -N 'http://localhost:8081/toys/event-source?sse-access-token=eyJ...KDA'

HTTP/1.1 200 OK
Content-Type: text/event-stream; charset=UTF-8
Cache-Control: no-cache
Cache-Control: no-transform
Connection: close
X-Accel-Buffering: no
Date: Fri, 12 Dec 2025 22:19:01 GMT

:

event: toy-purchased
data: {
data:   "toy": {
data:     "toyId": "036bd776-3ad2-4b0b-9f58-63aff05946aa",
data:     "name": "teddy",
data:     "price": 10.25,
data:     "priceDescription": "£ 10,25",
data:     "currencyCode": "GBP",
data:     "currencySymbol": "£",
data:     "currencyDescription": "Libra esterlina",
data:     "createdAt": "2025-12-12T22:19:00.421502Z",
data:     "createdAtDescription": "12 de dez. de 2025 19:19"
data:   },
data:   "purchase": {
data:     "purchaseId": "036bd776-3ad2-4b0b-9f58-63aff05946aa",
data:     "accountId": "08d0ba3e-b19c-4317-a146-583860fcb5fd",
data:     "toyId": "036bd776-3ad2-4b0b-9f58-63aff05946aa",
data:     "price": 10.25,
data:     "priceDescription": "£ 10,25",
data:     "currencyCode": "GBP",
data:     "currencySymbol": "£",
data:     "currencyDescription": "Libra esterlina",
data:     "creditCardTransactionId": "b86de979-d080-496c-9df8-116e401b4379",
data:     "createdAt": "2025-12-12T22:19:35.679794Z",
data:     "createdAtDescription": "12 de dez. de 2025 19:19"
data:   }
data: }
```

#### Model Context Protocol (MCP)

The read-only MCP endpoint is `http://127.0.0.1:8082/mcp`. MCP clients can sign in with OAuth. The manual token flow is useful for `curl` and clients configured with a bearer token.

##### Sign in with OAuth

Use an OAuth-capable MCP client that supports a preconfigured public client ID.

| Setting | Default |
| --- | --- |
| MCP resource URL | `http://127.0.0.1:8082/mcp` |
| OAuth issuer | `http://127.0.0.1:8080` |
| Public client ID | `toy-store-mcp` |
| Scope | `mcp:read` |
| PKCE method | `S256` |
| Redirect URI | `http://127.0.0.1:<client-port>/oauth/callback` |

Connect using the numeric loopback MCP URL. The initial `401` challenge points the client to protected-resource metadata, which identifies the issuer. Sign in with a demo account in the browser and approve `mcp:read`. The client exchanges the authorization code, sends the access token with MCP requests, and can refresh it through the issuer's token endpoint.

The client chooses its loopback callback port. To configure different public URLs, set `TOYSTORE_OAUTH_ISSUER` to the HTTP API origin and `TOYSTORE_OAUTH_RESOURCE` to the exact MCP URL ending in `/mcp`. For example, with the HTTP port published on `18080`, set `TOYSTORE_OAUTH_ISSUER=http://127.0.0.1:18080`. For a custom MCP host, include its hostname or IP address without a port in `TOYSTORE_MCP_ALLOWED_HOSTS`. Set `TOYSTORE_OAUTH_REDIRECT_URI` if the client uses a different registered callback. Configure listener binds and Docker port publication separately.

The issuer holds grants in memory and generates fresh signing and sealing keys at startup. Authorize again after a restart.

##### Mint a bearer token manually

Ask the HTTP API to mint a short-lived MCP token for use in a manual request.

To reproduce the Brazilian Portuguese call below, first authenticate as
`customer@soklet.com` with `customer-password` and use that API token here.
Reusing the earlier administrator token produces English tool data.

```shell
% curl -i -X POST 'http://127.0.0.1:8080/accounts/mcp-access-token' \
  -H "Authorization: Bearer eyJhbG...c76fxc"
HTTP/1.1 200 OK
Content-Type: application/json;charset=UTF-8

{
  "accessToken": "eyJ...mcp"
}
```

The same `/mcp` endpoint serves November 2025 and July 2026. Both require a
current MCP bearer token for each request.

- A `2025-11-25` client sends `initialize`, retains the response's
  `Mcp-Session-Id`, and sends `notifications/initialized`. Subsequent
  requests carry the session ID and `MCP-Protocol-Version: 2025-11-25`.
  Sessions belong to the authenticated account. The client can close its
  session with an authenticated HTTP `DELETE /mcp`.
- A `2026-07-28` client sends its protocol version and capabilities on
  each request and can immediately call `server/discover` or a catalog method.

This July example calls `list_toys` using a token minted for the Brazilian
Portuguese customer account. Tool data follows the authenticated account's
locale. `Accept-Language` controls localizable MCP catalog metadata.

```shell
% curl -X POST 'http://127.0.0.1:8082/mcp' \
  -H "Authorization: Bearer eyJ...mcp" \
  -H "Content-Type: application/json; charset=UTF-8" \
  -H "Accept: application/json, text/event-stream" \
  -H "Accept-Language: pt-BR" \
  -H "MCP-Protocol-Version: 2026-07-28" \
  -H "MCP-Method: tools/call" \
  -H "MCP-Name: list_toys" \
  -d '{
    "jsonrpc":"2.0",
    "id":"req-1",
    "method":"tools/call",
    "params":{
      "_meta":{
        "io.modelcontextprotocol/protocolVersion":"2026-07-28",
        "io.modelcontextprotocol/clientCapabilities":{}
      },
      "name":"list_toys",
      "arguments":{}
    }
  }'
```

Authentication and scope are re-evaluated independently for each request: a
missing, malformed, expired, or wrong-audience credential returns `401`, while
an authenticated token without `mcp:read` returns `403`.

The MCP surface is intentionally narrow:

* `list_toys`
* `get_toy`
* `show_toy_catalog`, with a catalog App for compatible hosts and readable text fallback
* `resources/list` for concrete toy URIs and `resources/templates/list` for the `toystore://toys/{toyId}` template
* `resources/read` for a concrete URI such as `toystore://toys/<toy UUID>`
* `resources/read` for the static App at `ui://toystore/catalog-v1`
* July 2026 `skills/list` and `skills/get` for the authored `toy-catalog-guide`
* July 2026 `resources/read` for the guide's `SKILL.md` and supporting field reference

##### Read-only catalog App

Call `show_toy_catalog` to browse the catalog in a compatible MCP Apps host. It
accepts the same optional `query` toy-name prefix as `list_toys` and `GET /toys`.
Prefix matching ignores case and treats `%` and `_` as literal characters.
The ordinary result includes all matching toys in
`structuredContent` and readable text containing a localized count, each toy's
name, localized price, and currency code. Clients without Apps support keep this
text and structured result; they do not need to render a UI.

For searches with more than 2,000 matches, the App displays the first 2,000
and reports the total. Use a more specific prefix to narrow the list.

A November Apps host includes this capability during `initialize` in
`params.capabilities`:

```json
{"extensions":{"io.modelcontextprotocol/ui":{"mimeTypes":["text/html;profile=mcp-app"]}}}
```

A July Apps host advertises the same MIME type on each request in
`params._meta`.

```json
{
  "io.modelcontextprotocol/clientCapabilities": {
    "extensions": {
      "io.modelcontextprotocol/ui": {
        "mimeTypes": ["text/html;profile=mcp-app"]
      }
    }
  }
}
```

In the July example, place the capability beside
`io.modelcontextprotocol/protocolVersion` and use `show_toy_catalog` for both
`MCP-Name` and `params.name`. On either revision, optional filtering uses
`"arguments":{"query":"Catalog"}`.
The tool's `tools/list` descriptor then carries
`_meta.ui.resourceUri = "ui://toystore/catalog-v1"`. The custom `resources/list`
handler includes that exact resource only for Apps-capable requests, alongside
the existing live toy descriptors. Toy Store returns a single page. Omit
`params.cursor` when listing resources. Supplying a cursor returns JSON-RPC
error `-32602` (invalid parameters). Skills files remain in the separate Skills
catalog. Capabilities select presentation, not authorization: an authenticated
caller can still directly read the exact UI URI without first listing it.

The host reads that resource as `text/html;profile=mcp-app` and renders its
[packaged HTML](src/main/resources/mcp/apps/catalog.html) in its Apps sandbox.
This is a logical MCP resource URI, not a public HTTP page. The HTML is static:
no account, bearer token, or live catalog entry is interpolated into it. Catalog
data arrives through tool results. Filtering and refresh call the existing
read-only `list_toys` tool through the host bridge; the UI never calls the HTTP
API directly, asks for credentials, or performs a purchase or mutation.

Successful `list_toys` and `show_toy_catalog` results include `summary`, `toys`,
and `locale`. The server selects `locale` from the authenticated account's
preferences using the application's supported-language matcher: `en-US`,
`de-DE`, or `pt-BR`. The App uses that value for its headings, controls, and
status/error messages, while displaying prices and dates exactly as formatted
by the server. Its initial waiting view is English; older results without
`locale` and valid but unsupported locale tags also use English. A fresh
authorized result can change the App's language. Neither browser/host language
nor tool arguments choose the account's locale. The App's language is independent
of HTTP `Accept-Language`, which separately negotiates localizable MCP catalog
metadata. A host locale or time-zone
change clears the view and requires reopening it.

Every tool call and resource read independently requires the same MCP-audience,
`mcp:read` token, including refresh after the initial view has opened. The host
forwards its credentials; the UI does not own or receive them. Resource metadata
requests no extra permissions and no external connection, resource, or frame
origins, with same-origin-only base URIs and a preferred border. The host must
enforce the sandbox and policy; these are not browser protections implemented by
the Java server.

The interactive view requires an Apps host supporting the bridge and either
`2025-11-25` sessions or stateless `2026-07-28` requests. To try the
November flow in MCPJam Inspector 2.3.0, connect to `http://127.0.0.1:8082/mcp`
with the short-lived MCP bearer, open App Builder and run `show_toy_catalog`.
Add a toy through the HTTP API and click **Refresh** inside the catalog to see
the new row. [MCP Apps host compatibility](https://www.soklet.com/docs/mcp-apps#host-compatibility)

##### Catalog guidance Skill

The [catalog guide](src/main/resources/mcp/skills/en-US/toy-catalog-guide/SKILL.md)
explains how to browse and look up toys, interpret localized prices, and avoid
claiming unsupported inventory or purchasing capabilities. Its
[field reference](src/main/resources/mcp/skills/en-US/toy-catalog-guide/references/catalog-fields.md)
documents the existing tool and resource payloads. Both files are explicitly
authored in English (`en-US`), German (`de-DE`), and Brazilian Portuguese
(`pt-BR`). They are guidance, not a snapshot of the live catalog; no translation
occurs at request time.

[AppModule](src/main/java/com/soklet/toystore/AppModule.java) attaches the group
created by [ToyStoreMcpSkills](src/main/java/com/soklet/toystore/mcp/ToyStoreMcpSkills.java)
to the existing annotated endpoint using `withSkillGroups(...)`. The
generated tools, dynamic resource listing, dependency injection, and localization
remain in place. The files are fixed classpath resources packaged in the app;
no directories are scanned and no scripts are executed.

`skills/list` selects the language matched from the authenticated account's
locale using the application's existing string-locale matcher, with English
fallback. Positive `Accept-Language` preferences do not override that account
choice, but a zero-weight exclusion is respected: the most-specific matching
range wins, with the earliest range breaking ties. If the account variant is
excluded, eligible English is the fallback; if English is also excluded, the
group is omitted. Catalog metadata localization remains separately negotiated.

A Skills-aware client advertises the extension on each request. Using an MCP
token minted above, list the available guide:

```shell
% curl -X POST 'http://127.0.0.1:8082/mcp' \
  -H "Authorization: Bearer eyJ...mcp" \
  -H "Content-Type: application/json; charset=UTF-8" \
  -H "Accept: application/json, text/event-stream" \
  -H "MCP-Protocol-Version: 2026-07-28" \
  -H "MCP-Method: skills/list" \
  -d '{
    "jsonrpc":"2.0",
    "id":"skills-1",
    "method":"skills/list",
    "params":{"_meta":{
      "io.modelcontextprotocol/protocolVersion":"2026-07-28",
      "io.modelcontextprotocol/clientCapabilities":{
        "extensions":{"io.modelcontextprotocol/skills":{}}
      }
    }}
  }'
```

The selected entry's root URI is
`skill://toystore/v1/{locale}/toy-catalog-guide/SKILL.md`, where `{locale}` is
`en-US`, `de-DE`, or `pt-BR`. It includes the complete YAML frontmatter and a
manifest of both files with SHA-256 digests and raw byte sizes. To look up the
English entry directly, use `skills/get` in both the method header and JSON
method, and add `"uri":"skill://toystore/v1/en-US/toy-catalog-guide/SKILL.md"`
beside `_meta` in `params`. Neither Skills method uses `MCP-Name`. The example's
previous unversioned Skill URI is no longer registered.

Read the actual Markdown through the ordinary resource-read operation:

```shell
% curl -X POST 'http://127.0.0.1:8082/mcp' \
  -H "Authorization: Bearer eyJ...mcp" \
  -H "Content-Type: application/json; charset=UTF-8" \
  -H "Accept: application/json, text/event-stream" \
  -H "MCP-Protocol-Version: 2026-07-28" \
  -H "MCP-Method: resources/read" \
  -H "MCP-Name: skill://toystore/v1/en-US/toy-catalog-guide/SKILL.md" \
  -d '{
    "jsonrpc":"2.0",
    "id":"skills-2",
    "method":"resources/read",
    "params":{
      "_meta":{
        "io.modelcontextprotocol/protocolVersion":"2026-07-28",
        "io.modelcontextprotocol/clientCapabilities":{
          "extensions":{"io.modelcontextprotocol/skills":{}}
        }
      },
      "uri":"skill://toystore/v1/en-US/toy-catalog-guide/SKILL.md"
    }
  }'
```

For the supporting file, replace both the `MCP-Name` header and `uri` parameter
with `skill://toystore/v1/en-US/toy-catalog-guide/references/catalog-fields.md`.
Use `de-DE` or `pt-BR` instead of `en-US` to retrieve another authored variant.
Each variant retains its original bytes and stable digests regardless of the
request's account locale or language headers. These Skill files do not appear
in `resources/list` or `resources/templates/list`;
those catalogs describe the live toy resources, with the exact App resource
also listed for Apps-capable requests.

All variants are available by exact URI to every account admitted with a valid
MCP-audience, `mcp:read` token, even when another language is selected for listing
or a language exclusion hides the group. Selection is not authorization.
Listing or reading a Skill never bypasses the per-request authentication and
scope checks described above. Skill responses retain the
default private, zero-TTL cache policy. Publishing and retrieving a guide does
not activate it in an agent: whether to load and follow its guidance is a client
decision.

Live MCP subscriptions are intentionally not offered. The shared server and
simulator configuration explicitly selects
`McpSubscriptionAuthorizer.denyAllInstance()`: an authenticated `mcp:read`
credential permits catalog requests, not a subscription grant. Catalog
localization remains enabled. This policy is separate from the Toy Store's
existing HTTP/SSE event sources.

### Learning More

Please refer to the official Soklet website [https://www.soklet.com](https://www.soklet.com) for detailed documentation.

The Toy Store App has its own dedicated section at [https://www.soklet.com/docs/toystore-app](https://www.soklet.com/docs/toystore-app).
