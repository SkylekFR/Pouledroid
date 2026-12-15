"""Bearer-token ASGI middleware."""

from __future__ import annotations

import hmac
import json

OPEN_PATHS = ("/healthz",)


class BearerAuth:
    """Require `Authorization: Bearer <token>` on everything but OPEN_PATHS.
    A pure ASGI middleware, so it does not interfere with streaming responses."""

    def __init__(self, app, token: str):
        self.app = app
        self.token = token.encode()

    async def __call__(self, scope, receive, send):
        if scope["type"] != "http" or not self.token or scope.get("path") in OPEN_PATHS:
            return await self.app(scope, receive, send)
        headers = dict(scope.get("headers") or [])
        auth = headers.get(b"authorization", b"")
        given = auth[7:].strip() if auth[:7].lower() == b"bearer " else b""
        if not given or not hmac.compare_digest(given, self.token):
            await send({"type": "http.response.start", "status": 401,
                        "headers": [(b"content-type", b"application/json"), (b"www-authenticate", b"Bearer")]})
            await send({"type": "http.response.body", "body": json.dumps({"error": "unauthorized"}).encode()})
            return
        return await self.app(scope, receive, send)
