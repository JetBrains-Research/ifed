#!/usr/bin/env python3
import argparse
import base64
import json
import os
import re
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from pathlib import Path


PORTAL = "https://central.sonatype.com/api/v1/publisher"


def check_public_version(version: str) -> None:
    url = f"https://repo.maven.apache.org/maven2/org/jetbrains/ifed/agent-sdk/{version}/agent-sdk-{version}.pom"
    try:
        with urllib.request.urlopen(urllib.request.Request(url, method="HEAD"), timeout=30):
            raise ValueError(f"org.jetbrains.ifed:agent-sdk:{version} is already on Maven Central")
    except urllib.error.HTTPError as error:
        if error.code != 404:
            raise


def portal_token() -> str:
    username = os.environ["IFED_CENTRAL_PORTAL_USERNAME"]
    password = os.environ["IFED_CENTRAL_PORTAL_PASSWORD"]
    if not username or not password:
        raise ValueError("Central Portal user token credentials are missing")
    return base64.b64encode(f"{username}:{password}".encode()).decode()


def check_portal_version(version: str) -> None:
    token = portal_token()
    coordinate = f"org.jetbrains.ifed:agent-sdk:{version}"
    purl = f"pkg:maven/org.jetbrains.ifed/agent-sdk@{version}"
    page = 0
    while True:
        query = urllib.parse.urlencode({"namespace": "org.jetbrains.ifed", "page": page, "size": 100})
        request = urllib.request.Request(
            f"{PORTAL}/deployments?{query}", headers={"Authorization": f"Bearer {token}"}
        )
        with urllib.request.urlopen(request, timeout=30) as response:
            listing = json.load(response)
        for deployment in listing["deployments"]:
            components = deployment.get("deploymentComponents") or []
            if deployment.get("deploymentName") == coordinate or any(
                component.get("purl") == purl for component in components
            ):
                raise ValueError(f"{coordinate} already has a Central Portal deployment: {deployment['deploymentId']}")
        if page + 1 >= listing["pageCount"]:
            return
        page += 1


def portal_request(url: str, token: str, data: bytes, content_type: str | None = None) -> bytes:
    headers = {"Authorization": f"Bearer {token}"}
    if content_type:
        headers["Content-Type"] = content_type
    request = urllib.request.Request(url, data=data, headers=headers, method="POST")
    with urllib.request.urlopen(request, timeout=600) as response:
        return response.read()


def upload(bundle: Path, version: str) -> str:
    token = portal_token()
    boundary = uuid.uuid4().hex
    body = (
        f"--{boundary}\r\n"
        f'Content-Disposition: form-data; name="bundle"; filename="{bundle.name}"\r\n'
        "Content-Type: application/octet-stream\r\n\r\n"
    ).encode() + bundle.read_bytes() + f"\r\n--{boundary}--\r\n".encode()
    query = urllib.parse.urlencode({"publishingType": "USER_MANAGED", "name": f"org.jetbrains.ifed:agent-sdk:{version}"})
    deployment_id = portal_request(
        f"{PORTAL}/upload?{query}", token, body, f"multipart/form-data; boundary={boundary}"
    ).decode().strip()
    if not re.fullmatch(r"[0-9a-fA-F-]{36}", deployment_id):
        raise ValueError("Central Portal returned an invalid deployment ID")
    print(f"Central Portal deployment ID: {deployment_id}", flush=True)
    summary_path = os.environ.get("GITHUB_STEP_SUMMARY")
    if summary_path:
        with open(summary_path, "a") as summary:
            summary.write(f"Maven Central deployment: `{deployment_id}` for `org.jetbrains.ifed:agent-sdk:{version}`.\n")
    for _ in range(120):
        state = json.loads(portal_request(f"{PORTAL}/status?id={deployment_id}", token, b""))
        if state.get("deploymentId") != deployment_id:
            raise ValueError("Central Portal status returned a different deployment ID")
        deployment_state = state.get("deploymentState")
        if deployment_state == "VALIDATED":
            print(f"Validated in Central Portal; publish manually after approval: {deployment_id}")
            return deployment_id
        if deployment_state == "FAILED":
            raise ValueError(f"Central Portal validation failed: {str(state.get('errors', []))[:4000]}")
        if deployment_state not in {"PENDING", "VALIDATING"}:
            raise ValueError(f"Unexpected Central Portal state: {deployment_state}")
        time.sleep(15)
    raise TimeoutError(f"Central Portal validation is still pending for deployment {deployment_id}")


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("command", choices=("check-public", "check-portal", "upload"))
    parser.add_argument("version")
    parser.add_argument("bundle", type=Path, nargs="?")
    args = parser.parse_args()
    if not re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+", args.version):
        parser.error("version must be numeric major.minor.patch")
    if args.command == "check-public":
        check_public_version(args.version)
        return
    if args.command == "check-portal":
        check_portal_version(args.version)
        return
    if args.bundle is None:
        parser.error("upload requires a signed bundle")
    if not args.bundle.is_file() or args.bundle.stat().st_size == 0:
        parser.error("signed bundle is missing")
    check_public_version(args.version)
    check_portal_version(args.version)
    upload(args.bundle, args.version)


if __name__ == "__main__":
    main()
