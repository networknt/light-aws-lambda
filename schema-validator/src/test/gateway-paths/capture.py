"""Temporary handler for the isolated GET /pets/{petId} test route. No event logging."""

import json


def handler(event, context):
    path = event.get("path", "")
    pet_id = (event.get("pathParameters") or {}).get("petId")
    if (event.get("httpMethod") != "GET" or not event.get("requestContext")
            or event.get("version") not in (None, "1.0")
            or not path.startswith("/pets/") or not pet_id):
        return {"statusCode": 400, "body": "Expected a v1 GET /pets/{petId} event"}

    # Never return the original event. The replay needs only these three fields.
    result = {"path": path, "pathParameters": {"petId": pet_id}}
    if "version" in event:
        result["version"] = event["version"]
    return {"statusCode": 200, "body": json.dumps(result)}
