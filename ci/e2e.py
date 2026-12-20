"""Run against a disposable Shortlink container on localhost."""
import http.client
from urllib.parse import urlsplit, urlencode
from uuid import UUID


def request(method, path, status, token=None, fields=None):
    headers = {}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    if fields:
        headers["Content-Type"] = "application/x-www-form-urlencoded"
    conn = http.client.HTTPConnection("127.0.0.1", 8080, timeout=5)
    try:
        conn.request(method, path, urlencode(fields) if fields else None, headers)
        response = conn.getresponse()
        if response.status != status:
            raise RuntimeError(f"{method}: expected {status}, got {response.status}")
        print(method, status)
        return response.read().decode().strip(), response.getheader("Location")
    finally:
        conn.close()


owner = UUID(request("POST", "/api/users", 201)[0])
destination = "https://example.org/test?q=one"
link, _ = request("POST", "/api/links", 201, owner, {"url": destination, "limit": 1})
path = urlsplit(link.splitlines()[0]).path
if request("GET", path, 302)[1] != destination:
    raise RuntimeError("Unexpected redirect destination")
request("GET", path, 429)
