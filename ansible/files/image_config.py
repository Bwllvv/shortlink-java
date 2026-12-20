"""Return the digest of the Docker config, independent of the image store."""
import hashlib
import json
import subprocess
import sys
import tarfile


def config_digest(image):
    with subprocess.Popen(["docker", "image", "save", image], stdout=subprocess.PIPE) as proc:
        hashes = {}
        manifest = None
        with tarfile.open(fileobj=proc.stdout, mode="r|") as archive:
            for entry in archive:
                if not entry.isfile() or entry.size > 4 * 1024 * 1024:
                    continue
                data = archive.extractfile(entry).read()
                if entry.name == "manifest.json":
                    manifest = json.loads(data)
                hashes[entry.name] = hashlib.sha256(data).hexdigest()
        proc.stdout.read()
        if proc.wait() or not manifest or len(manifest) != 1:
            raise RuntimeError("Expected exactly one saved image")
        return "sha256:" + hashes[manifest[0]["Config"]]


if __name__ == "__main__":
    print(config_digest(sys.argv[1]))
