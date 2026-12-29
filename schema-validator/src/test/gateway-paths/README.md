# Replay API Gateway path parameters for #192

Configure both routes on each isolated, access-controlled test API. Use REST
API Lambda proxy integration and HTTP API [payload format 1.0](https://docs.aws.amazon.com/apigateway/latest/developerguide/http-api-develop-integrations-lambda.html).
Use the Python handler `capture.handler` in this directory for all four integrations.

| Gateway route | Request path | Captured parameter |
| --- | --- | --- |
| `GET /pets/{petId}` | `/pets/<segment>` | `petId` |
| `GET /{proxy+}` | `/fallback/<segment>` | `proxy` |

Leave `/fallback` unmapped so the greedy route receives those requests.
The replay maps them to the application's `/fallback/{petId}` template.
Use the default HTTP API stage and no path rewrites, custom domain mappings
or event transformations. Include the REST stage in the invocation URL.

Only send the synthetic values below. Keep the files outside the repo.
Do not save headers, raw events, logs, account identifiers or tokens.
Go through each deployed route. Direct Lambda invocation and console test
events do not establish what reaches the integration.

## Collect the responses

Set `REST_BASE` and `HTTP_BASE` to the respective invocation URLs without a trailing slash.
Use an authorized HTTP client that preserves the literal request target. The Bash
example assumes curl is configured for the test routes' authentication.

```bash
captures=$(mktemp -d)
capture_paths() {
    local api=$1 base=$2 route=$3 prefix=$4 probe segment file status
    while read -r probe segment; do
        file="$captures/$api-$route-$probe"
        status=$(curl --fail --silent --show-error --path-as-is \
            "$base/$prefix/$segment" --output "$file.json" --write-out '%{http_code}') || {
            if [[ $probe == slash && $status == 4?? ]]; then
                printf '%s\n' "$status" > "$file.status"
                continue
            fi
            return 1
        }
        [[ $status == 200 ]] || return 1
    done <<'CASES'
mixed New%20York%2B%25+%2520
literal A%2520B
comma a%2Cb,c
lowercase a%2cb,c
utf8 caf%C3%A9
slash a%2Fb
CASES
}
capture_paths rest "$REST_BASE" named pets &&
capture_paths rest "$REST_BASE" proxy fallback &&
capture_paths http "$HTTP_BASE" named pets &&
capture_paths http "$HTTP_BASE" proxy fallback
```

Inspect all 24 outcomes. Record the API type, date, route, `path`,
`pathParameters.petId` or `pathParameters.proxy`, and `requestContextPath`
(the original `requestContext.path`, omitted if unavailable). Only the HTTP
API responses should have `"version":"1.0"`. The handler excludes every
other context field. Check the four slash outcomes manually, including any
HTTP status if the request did not reach the handler. Remove the temporary
routes and function when finished.

## Replay on each branch

Run from the repository root, using the same absolute directory on both branches.

```bash
mvn -pl schema-validator -am test -Dtest=GatewayPathReplayTest \
    -Dsurefire.failIfNoSpecifiedTests=false -Dgateway.captureDir="$captures"
```

Expect 20 synthetic controls and 40 replay checks (two APIs, two routes,
five probes, two declaration locations). Without the property only the
controls run. Generated files can test the harness but cannot establish
AWS behavior.

Each capture gets independent tests for the inherited and operation-level
parameter. The test reconstructs GET and a v1 request context and passes
the captured fields unchanged. Each test also rejects a deliberately
different value. Failure messages include the file, declaration location
and captured path fields.

| Probe | Expected logical value | What it checks |
| --- | --- | --- |
| mixed | `New York+%+%20` | Space, encoded and literal plus, percent and one decoding pass |
| literal | `A%20B` | A second pass converts the literal escape to a space. The bare percent in the mixed example can mask this. |
| comma | Two items, `a,b` and `c` | Split simple-style collections before decoding escaped separators |
| lowercase | Two items, `a,b` and `c` | Compare lowercase `%2c` with uppercase `%2C` |
| utf8 | `café` | UTF-8 percent decoding |
| slash | Observe only | A decoded slash may change the segment count or route |

Compare the wire segment with all three path fields before changing the
validator. Equal strings alone cannot distinguish encoded input from an
already decoded value. If both `path` and the parameter lose the escaped
comma, check whether `requestContextPath` still contains it. Payload 2.0
uses a different event shape and is outside this check.
