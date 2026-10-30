#!/usr/bin/env python3
from pathlib import Path
from xml.etree import ElementTree


ROOT = Path(__file__).resolve().parents[2]
HOST_GROUPS = {
    "ch.qos.logback",
    "net.java.dev.jna",
    "org.jetbrains.kotlin",
    "org.jetbrains.kotlinx",
    "org.slf4j",
}
NS = {"m": "http://maven.apache.org/POM/4.0.0"}


def value(node: ElementTree.Element, path: str) -> str:
    found = node.find(path, NS)
    if found is None or not found.text:
        raise ValueError(f"Missing POM field: {path}")
    return found.text


def dependencies(pom: ElementTree.Element) -> set[str]:
    result = set()
    for node in pom.findall("m:dependencies/m:dependency", NS):
        if value(node, "m:scope") != "compile":
            raise ValueError("SDK host dependency must have compile scope")
        result.add(":".join(value(node, f"m:{field}") for field in ("groupId", "artifactId", "version")))
    return result


def check() -> None:
    publication_dir = ROOT / "agent/factory/build/publications"
    central = ElementTree.parse(publication_dir / "central/pom-default.xml").getroot()
    private = ElementTree.parse(publication_dir / "ifed/pom-default.xml").getroot()
    if (value(central, "m:groupId"), value(central, "m:artifactId")) != ("org.jetbrains.ifed", "agent-sdk"):
        raise ValueError("Central SDK coordinate changed")
    if (value(private, "m:groupId"), value(private, "m:artifactId")) != (
        "org.jetbrains.ifed.agent.factory", "agent-factory"
    ):
        raise ValueError("Private SDK coordinate changed")
    if private.find("m:dependencies", NS) is not None:
        raise ValueError("Private SDK POM must retain its host-provided dependency contract")
    report = ROOT / "agent/factory/build/reports/agent-sdk-third-party-runtime.txt"
    expected = {line for line in report.read_text().splitlines() if line.split(":", 1)[0] in HOST_GROUPS}
    actual = dependencies(central)
    if len(actual) != 15 or actual != expected:
        raise ValueError(f"Central SDK host dependencies changed; missing: {sorted(expected - actual)}; extra: {sorted(actual - expected)}")
    for field in ("name", "description", "url", "licenses/license/name", "developers/developer/name", "scm/url"):
        value(central, "m:" + field.replace("/", "/m:"))


if __name__ == "__main__":
    check()
