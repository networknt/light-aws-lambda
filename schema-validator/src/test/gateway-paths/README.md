# Replay API Gateway path parameters for #192

Use two isolated, access-controlled AWS test routes with Lambda proxy integration.
Configure `GET /pets/{petId}` on a REST API and on an HTTP API with
[payload format 1.0](https://docs.aws.amazon.com/apigateway/latest/developerguide/http-api-develop-integrations-lambda.html).
Use the default HTTP API stage and no path rewrites, custom domain mappings or
event transformations. The REST stage belongs in the invocation URL.
Use the Python handler `capture.handler` in this directory for both integrations.

Only send the three synthetic values below. The handler returns the path,
the named value and the version if supplied. Keep the files outside the repo.
Do not save request headers, raw events, logs, account identifiers or tokens.
Do not invoke Lambda directly or use the API Gateway console's test invocation.
The request must go through each actual deployed route.

## Collect the six responses

Set `REST_BASE` and `HTTP_BASE` to the respective invocation URLs without a trailing slash.
Use an authorized HTTP client that preserves the literal request target. The Bash
example assumes curl is configured for the test routes' authentication.

```bash
captures=$(mktemp -d)
capture_paths() {
    local api=$1 base=$2 probe segment
    while read -r probe segment; do
        curl --fail --silent --show-error --path-as-is \
            "$base/pets/$segment" --output "$captures/$api-$probe.json" || return 1
    done <<'CASES'
mixed New%20York%2B%25+%2520
literal A%2520B
comma a%2Cb,c
CASES
}
capture_paths rest "$REST_BASE" && capture_paths http "$HTTP_BASE"
```

Inspect the six files. The HTTP API should include `"version":"1.0"`.
Record the API type, capture date and exact path fields when reporting results.
Remove the temporary routes and function when finished.

## Replay on each branch

Run from the repository root, using the same absolute directory on both branches.

```bash
mvn -pl schema-validator -am test -Dtest=GatewayPathReplayTest \
    -Dsurefire.failIfNoSpecifiedTests=false -Dgateway.captureDir="$captures"
```

Without the property, only synthetic controls run and the capture test is skipped.
Check that the capture test ran with zero skips. Passing generated or emulated
files verifies the harness only. It does not establish AWS behavior.

The test supplies the captured strings unchanged to the v1 event model. It
reconstructs GET and a non-null request context, then exercises the named value
and the route fallback (proxy key only) against inherited and operation-level
parameters. Each case also rejects a deliberately different value.

| Probe | Expected logical value | What it checks |
| --- | --- | --- |
| mixed | `New York+%+%20` | Space, encoded and literal plus, percent and one decoding pass |
| literal | `A%20B` | A second pass converts the literal escape to a space. The bare percent in the mixed example can mask this. |
| comma | Two items, `a,b` and `c` | Split simple-style collections before decoding escaped separators |

If a case fails, compare the wire segment, `path` and `pathParameters.petId`.
Equal fields alone cannot distinguish encoded input from an already decoded
value. If both fields lose the escaped comma, the original item boundary
cannot be recovered from those strings alone. Preserve the observations
before changing the validator. HTTP API payload 2.0 uses a different event
shape and is outside this check.
