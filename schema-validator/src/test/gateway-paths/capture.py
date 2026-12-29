"""Temporary handler for isolated v1 path tests. No event logging."""

import json


def handler(event, context):
    path = event.get("path")
    request_context = event.get("requestContext")
    parameters = event.get("pathParameters") or {}
    selected = {key: parameters[key] for key in ("petId", "proxy") if parameters.get(key)}
    if (event.get("httpMethod") != "GET" or not isinstance(request_context, dict)
            or not request_context or event.get("version") not in (None, "1.0")
            or not isinstance(path, str) or not path.startswith(("/pets/", "/fallback/"))
            or len(selected) != 1 or not all(isinstance(v, str) for v in selected.values())):
        return {"statusCode": 400, "body": "Expected a v1 GET with petId or proxy"}

    # Project only the path fields. Never copy the context or other parameters.
    result = {"path": path, "pathParameters": selected}
    context_path = request_context.get("path")
    if isinstance(context_path, str):
        result["requestContextPath"] = context_path
    if "version" in event:
        result["version"] = event["version"]
    return {"statusCode": 200, "body": json.dumps(result)}
