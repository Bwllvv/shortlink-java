"""Download a release artifact in bounded ranges, validating the complete ZIP."""
import hashlib
import os
import shutil
import tempfile
import time
import zipfile
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

import requests

artifact_id = int(os.environ["ARTIFACT_ID"])
api = f'{os.environ["GITHUB_API_URL"]}/repos/{os.environ["GITHUB_REPOSITORY"]}'
url = f"{api}/actions/artifacts/{artifact_id}"
headers = {"Authorization": "Bearer " + os.environ["GH_TOKEN"]}
meta = requests.get(url, headers=headers, timeout=30)
meta.raise_for_status()
size = meta.json()["size_in_bytes"]
redirect = requests.get(url + "/zip", headers=headers, allow_redirects=False, timeout=30)
if redirect.status_code != 302:
    raise RuntimeError(f"Unexpected redirect status {redirect.status_code}")
blob = redirect.headers["Location"]
step = 4 * 1024**2


def fetch(start):
    end = min(start + step, size) - 1
    part = Path(folder) / str(start)
    for attempt in range(5):
        try:
            with requests.get(blob, headers={"Range": f"bytes={start}-{end}"},
                              stream=True, timeout=(10, 45)) as response:
                if (response.status_code == 206 and
                        response.headers.get("Content-Range") == f"bytes {start}-{end}/{size}"):
                    with part.open("wb") as output:
                        for chunk in response.iter_content(65536):
                            output.write(chunk)
                    if part.stat().st_size == end - start + 1:
                        print(f"Verified range {start}-{end}", flush=True)
                        return part
        except requests.RequestException:
            pass  # Signed download URLs must stay out of CI logs.
        time.sleep(2 ** attempt)
    raise RuntimeError(f"Incomplete range {start}-{end}")


with tempfile.TemporaryDirectory() as folder:
    archive = Path(folder) / "artifact.zip"
    with ThreadPoolExecutor(8) as pool, archive.open("wb") as output:
        for part in pool.map(fetch, range(0, size, step)):
            with part.open("rb") as stream:
                shutil.copyfileobj(stream, output)
    with archive.open("rb") as stream:
        if hashlib.file_digest(stream, "sha256").hexdigest() != os.environ["ARTIFACT_SHA"]:
            raise RuntimeError("Artifact SHA-256 mismatch")
    with zipfile.ZipFile(archive) as package:
        package.extract("release.tar.gz")
