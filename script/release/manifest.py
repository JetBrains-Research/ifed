#!/usr/bin/env python3
import argparse
import hashlib
import json
import re
import sys
from pathlib import Path
from urllib.parse import urlparse


SHA256 = re.compile(r"[0-9a-f]{64}\Z")
COMMIT = re.compile(r"[0-9a-f]{40}\Z")
IFED_IMAGE = re.compile(r"ghcr\.io/jetbrains-research/ifed(?:-[a-z0-9-]+)?@sha256:[0-9a-f]{64}\Z")
TRAEFIK_IMAGE = re.compile(r"docker\.io/library/traefik@sha256:[0-9a-f]{64}\Z")
PUBLIC_HOSTS = {"github.com", "files.pythonhosted.org", "repo.maven.apache.org"}


def digest(path):
    with path.open("rb") as source:
        return hashlib.file_digest(source, "sha256").hexdigest()


def check_url(url):
    parsed = urlparse(url)
    if parsed.scheme != "https" or parsed.hostname not in PUBLIC_HOSTS or parsed.username or parsed.password:
        raise ValueError(f"Artifact URL is not an approved public source: {url}")
    if not parsed.path or parsed.query or parsed.fragment:
        raise ValueError(f"Artifact URL must identify one immutable file: {url}")


def check_manifest(manifest):
    if set(manifest) != {"schema", "release", "sourceCommit", "artifacts"} or manifest["schema"] != 1:
        raise ValueError("Invalid release manifest header")
    if not isinstance(manifest["release"], str) or not re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9._-]*", manifest["release"]):
        raise ValueError("Invalid release identifier")
    if not isinstance(manifest["sourceCommit"], str) or not COMMIT.fullmatch(manifest["sourceCommit"]):
        raise ValueError("Invalid source commit")
    artifacts = manifest["artifacts"]
    if not isinstance(artifacts, list) or not artifacts:
        raise ValueError("Release has no artifacts")
    names = set()
    for artifact in artifacts:
        if not isinstance(artifact, dict) or artifact.get("kind") not in {"file", "image"}:
            raise ValueError("Invalid artifact")
        name = artifact.get("name")
        version = artifact.get("version")
        if not isinstance(name, str) or not re.fullmatch(r"[a-z0-9][a-z0-9._-]*", name) or name in names:
            raise ValueError(f"Invalid or duplicate artifact name: {name}")
        if not isinstance(version, str) or not re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9._+-]*", version):
            raise ValueError(f"Invalid artifact version: {name}")
        names.add(name)
        if artifact["kind"] == "file":
            if set(artifact) != {"kind", "name", "version", "url", "sha256", "size"}:
                raise ValueError(f"Invalid file artifact: {name}")
            if not isinstance(artifact["url"], str):
                raise ValueError(f"Invalid file URL: {name}")
            check_url(artifact["url"])
            if not isinstance(artifact["sha256"], str) or not SHA256.fullmatch(artifact["sha256"]):
                raise ValueError(f"Invalid file checksum: {name}")
            if type(artifact["size"]) is not int or artifact["size"] <= 0:
                raise ValueError(f"Invalid file size: {name}")
        else:
            ref = artifact.get("ref")
            if set(artifact) != {"kind", "name", "version", "ref"} or not isinstance(ref, str):
                raise ValueError(f"Image must use a public immutable digest: {name}")
            if not IFED_IMAGE.fullmatch(ref) and not (name == "api-gate" and TRAEFIK_IMAGE.fullmatch(ref)):
                raise ValueError(f"Image must use a public immutable digest: {name}")


def create(spec, release, source_commit):
    artifacts = []
    if set(spec) != {"files", "images"} or not isinstance(spec["files"], list) or not isinstance(spec["images"], list):
        raise ValueError("Invalid release artifact specification")
    for item in spec["files"]:
        if set(item) != {"name", "version", "path", "url"}:
            raise ValueError("Invalid file input")
        path = Path(item["path"])
        if not path.is_file() or path.is_symlink() or path.stat().st_size == 0:
            raise ValueError(f"Missing or empty artifact: {path}")
        artifacts.append({"kind": "file", "name": item["name"], "version": item["version"],
                          "url": item["url"], "sha256": digest(path), "size": path.stat().st_size})
    for item in spec["images"]:
        if set(item) != {"name", "version", "ref"}:
            raise ValueError("Invalid image input")
        artifacts.append({"kind": "image", **item})
    manifest = {"schema": 1, "release": release, "sourceCommit": source_commit,
                "artifacts": sorted(artifacts, key=lambda artifact: artifact["name"])}
    check_manifest(manifest)
    return manifest


def main():
    parser = argparse.ArgumentParser()
    commands = parser.add_subparsers(dest="command", required=True)
    build = commands.add_parser("create")
    build.add_argument("spec", type=Path)
    build.add_argument("--release", required=True)
    build.add_argument("--source-commit", required=True)
    build.add_argument("--output", type=Path, required=True)
    verify = commands.add_parser("verify")
    verify.add_argument("manifest", type=Path)
    verify.add_argument("--sha256", required=True)
    args = parser.parse_args()
    if args.command == "create":
        manifest = create(json.loads(args.spec.read_text()), args.release, args.source_commit)
        data = (json.dumps(manifest, sort_keys=True, separators=(",", ":")) + "\n").encode()
        args.output.write_bytes(data)
        print(hashlib.sha256(data).hexdigest())
    else:
        if not SHA256.fullmatch(args.sha256) or digest(args.manifest) != args.sha256:
            raise ValueError("Release manifest digest mismatch")
        check_manifest(json.loads(args.manifest.read_text()))
        print("Release manifest verified")


if __name__ == "__main__":
    try:
        main()
    except (ValueError, KeyError, OSError, json.JSONDecodeError) as error:
        sys.exit(f"release manifest: {error}")
