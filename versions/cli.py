#!/usr/bin/env python3
"""Derive each component's semver from its public surface (API + the transitive Gradle closure it bundles),
not by hand; deploys are gated on it.

The `assembly` facet IS the resolved transitive Gradle closure — each bundled internal module as a
surface-hash, each third-party as its resolved version — so a change in anything a component bundles ripples
into its version automatically. There is no hand-declared dependency graph: the graph is Gradle's. Such
bundled changes bump only `patch` — "inclusion != severity": a component's own contract severity lives on
itself, not on everything that bundles it. Cross-version compatibility is the runtime gate's job
(docs/dev/contract-versioning.md), not a downstream's semver, so a breaking upstream surfacing as a
downstream patch is by design.

Commands: show (report drift, bump on confirm) · deploy <env> (gate then deploy) · rebase (refresh golden) · live (versions per env).
Run `./version` for usage.
"""
import argparse
import hashlib
import json
import os
import shutil
import subprocess
import sys
import tempfile

SEV = {"none": 0, "patch": 1, "additive": 2, "breaking": 3}


def _paint(code, s):  # ANSI color only when writing to a terminal
    return f"\033[{code}m{s}\033[0m" if sys.stdout.isatty() else s


def _parse_ver(v):
    xs = (v.split(".") + ["0", "0", "0"])[:3]
    return tuple(int(x) for x in xs)


def _bump(ver, cls):
    M, m, p = _parse_ver(ver)
    return {"breaking": f"{M + 1}.0.0", "additive": f"{M}.{m + 1}.0", "patch": f"{M}.{m}.{p + 1}"}.get(cls, ver)


def _semver_delta(old, new):
    """Class of a re-exposed dep's version move: major->breaking, minor->additive, patch->patch, downgrade->breaking."""
    try:
        o, n = _parse_ver(old), _parse_ver(new)
    except Exception:
        return "breaking"
    if n < o or n[0] != o[0]:
        return "breaking"
    return "additive" if n[1] != o[1] else "patch"


def _contract_cell(versions):
    """Combine a contract's per-carrier versions into a `./version live` cell + ANSI color: sides agree ->
    the single version (plain); diverge -> 'lo <-> hi', yellow (33) for minor/patch drift, red (31) for a
    major/incompatible gap; none deployed -> '—'."""
    present = [v for v in versions if v]
    if not present:
        return "—", None
    distinct = sorted(set(present), key=_parse_ver)
    if len(distinct) == 1:
        return distinct[0], None
    lo, hi = distinct[0], distinct[-1]
    return f"{lo} <-> {hi}", ("31" if _semver_delta(lo, hi) == "breaking" else "33")


def _buf_breaking(prev_proto, cur_proto):
    """True if cur breaks prev under buf's WIRE rules, False if wire-compatible, None if buf is unavailable.
    Needs `buf` on PATH or $IFED_BUF (an env dependency, like libtorch); the wire contract can't classify without it."""
    buf = os.environ.get("IFED_BUF") or shutil.which("buf")
    if not buf:
        return None
    cfg = "version: v2\nbreaking:\n  use:\n    - WIRE\n"
    with tempfile.TemporaryDirectory() as d:
        base, curr, img = os.path.join(d, "base"), os.path.join(d, "curr"), os.path.join(d, "base.binpb")
        for mod, text in ((base, prev_proto), (curr, cur_proto)):
            os.makedirs(mod)
            with open(os.path.join(mod, "c.proto"), "w") as f:
                f.write(text)
            with open(os.path.join(mod, "buf.yaml"), "w") as f:
                f.write(cfg)
        if subprocess.run([buf, "build", base, "-o", img], capture_output=True, text=True).returncode != 0:
            return None  # can't build the baseline image — treat as unknown, not a false "compatible"
        return subprocess.run([buf, "breaking", curr, "--against", img], capture_output=True, text=True).returncode != 0


def _classify_wire(name, prev, cur):
    """A proto-wire facet: identical => none; else `buf breaking` => major, wire-compatible change => minor.
    (Same-type field reorders are wire-decodable and NOT flagged until @ProtoNumber pinning lands — see design doc.)"""
    if prev == cur:
        return []
    breaking = _buf_breaking(prev, cur)
    if breaking is None:  # buf unavailable / baseline unbuildable: conservative — an unclassified wire change is breaking
        return [("breaking", f"{name}: wire changed (buf unavailable — conservative default)")]
    return [("breaking", f"{name}: wire BREAKING (buf)") if breaking else ("additive", f"{name}: wire additive (buf)")]


def _classify_part(name, prev, cur):
    if prev.get("kind") != cur.get("kind"):
        return [("breaking", f"{name}: kind changed")]
    kind = cur.get("kind", "structural")
    if kind == "wire":  # agent<->server wire descriptor: classified by buf, not the structural differ
        return _classify_wire(name, prev.get("proto", ""), cur.get("proto", ""))
    if kind == "impl":  # own-source hash: a boolean signal — changed => patch (impl change, no api effect)
        return [("patch", f"{name}: impl changed")] if prev.get("hash") != cur.get("hash") else []
    if kind == "behavioral":
        return [("breaking", f"{name}: behavioral spec changed")] if prev.get("spec") != cur.get("spec") else []
    if kind == "assembly":
        out, pd, cd = [], prev.get("deps", {}), cur.get("deps", {})
        for d in cd:
            if d not in pd:
                out.append(("patch", f"+dep {d}@{cd[d]}"))
            elif pd[d] != cd[d]:
                out.append(("patch", f"dep {d} {pd[d]}->{cd[d]}"))
        for d in pd:
            if d not in cd:
                out.append(("patch", f"-dep {d}"))
        return out
    if kind == "reexposed":  # api-scoped third-party: classify by its own semver
        out, pd, cd = [], prev.get("deps", {}), cur.get("deps", {})
        for d in cd:
            if d not in pd:
                out.append(("additive", f"+reexposed {d}@{cd[d]}"))
            elif pd[d] != cd[d]:
                out.append((_semver_delta(pd[d], cd[d]), f"reexposed {d} {pd[d]}->{cd[d]}"))
        for d in pd:
            if d not in cd:
                out.append(("breaking", f"-reexposed {d}"))
        return out
    out, pm, cm = [], prev.get("members", {}), cur.get("members", {})
    for mn in cm:
        if mn not in pm:
            req = cm[mn].get("required")
            out.append(("breaking", f"added required field {name}.{mn}") if req
                       else ("additive", f"added optional field {name}.{mn}"))
    for mn in pm:
        if mn not in cm:
            out.append(("breaking", f"removed field {name}.{mn}"))
    for mn in cm:
        if mn in pm:
            a, b = pm[mn], cm[mn]
            if a.get("type") != b.get("type"):
                out.append(("breaking", f"type of {name}.{mn} changed"))
            elif a.get("tag") != b.get("tag"):
                out.append(("breaking", f"tag of {name}.{mn} changed"))
            elif a.get("required") != b.get("required"):
                out.append(("additive", f"relaxed {name}.{mn}") if a.get("required")
                           else ("breaking", f"tightened {name}.{mn}"))
    return out


def _classify(prev_parts, cur_parts):
    reasons = []
    for p in cur_parts:
        if p not in prev_parts:
            reasons.append(("additive", f"added part {p}"))
    for p in prev_parts:
        if p not in cur_parts:
            reasons.append(("breaking", f"removed part {p}"))
    for p in cur_parts:
        if p in prev_parts:
            reasons += _classify_part(p, prev_parts[p], cur_parts[p])
    cls = "none"
    for sev, _ in reasons:
        if SEV[sev] > SEV[cls]:
            cls = sev
    return cls, reasons


def _write_state(path, state):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w") as f:
        json.dump(state, f, indent=2, sort_keys=True)
        f.write("\n")


def _run_probe(cmd):
    r = subprocess.run(cmd, shell=True, capture_output=True, text=True)
    if r.returncode != 0:
        raise RuntimeError((r.stderr or r.stdout or "probe failed").strip().splitlines()[-1])
    return json.loads(r.stdout)


def _digest(surface):
    """Stable 12-hex digest of a component's (effective) surface — canonical JSON."""
    return hashlib.sha256(json.dumps(surface, sort_keys=True, separators=(",", ":")).encode()).hexdigest()[:12]


def _topo(nodes, deps_of):
    """Leaves-first order over the derived component graph; a cycle is an error."""
    order, seen, temp = [], set(), set()

    def visit(n):
        if n in seen:
            return
        if n in temp:
            sys.exit(f"dependency cycle at {n}")
        temp.add(n)
        for d in deps_of(n):
            visit(d)
        temp.discard(n)
        seen.add(n)
        order.append(n)

    for n in sorted(nodes):
        visit(n)
    return order


def _plan(state_dir, seed_version):
    """Probe every component, then classify each against its golden. A component references a DEPENDENCY
    COMPONENT (any assembly entry whose module path maps to a registered component) by that component's full
    surface-DIGEST — recursive, since the digest already folds in the dependency's own deps. So a change
    anywhere in the tree ripples up: own-api => major/minor, own-impl & impl-dep => patch, api-dep => major/minor.
    The component graph is DERIVED from the resolved assemblies (via registry `module`), not hand-declared."""
    reg_path = os.path.join(state_dir, "registry.json")
    if not os.path.exists(reg_path):
        sys.exit(f"no registry at {reg_path} — list components as {{ \"<name>\": {{ \"probe\": \"<cmd>\", \"module\": \"<:path>\" }} }}")
    with open(reg_path) as f:
        registry = json.load(f)
    # 1. probe every component (keep its seed hint aside)
    surfaces, seedvs, errors = {}, {}, {}
    for comp in registry:
        try:
            s = _run_probe(registry[comp]["probe"])
            seedvs[comp] = s.pop("$version", seed_version)
            surfaces[comp] = s
        except Exception as e:
            errors[comp] = str(e)
    # 2. map gradle module path -> component; derive the component graph from each surface's assembly
    mod2comp = {registry[c]["module"]: c for c in registry if registry[c].get("module") and c in surfaces}

    def comp_deps(c):
        deps = (surfaces[c].get("assembly") or {}).get("deps", {})
        return [mod2comp[p] for p in deps if p in mod2comp]

    # 3. leaves-first: substitute each dependency component's digest into its consumers' assembly, then digest
    digest, effective = {}, {}
    for comp in _topo(list(surfaces), comp_deps):
        s = json.loads(json.dumps(surfaces[comp]))  # deep copy
        deps = (s.get("assembly") or {}).get("deps", {})
        for p in list(deps):
            d = mod2comp.get(p)
            if d in digest:
                deps[p] = digest[d]  # a dependency component is referenced by its recursive surface-digest
        effective[comp] = s
        digest[comp] = _digest(s)
    # 4. classify each component's effective surface against its golden
    rows = []
    for comp in sorted(registry):
        row = {"comp": comp}
        if comp in errors:
            row.update(status="error", detail=errors[comp])
            rows.append(row)
            continue
        surface, path = effective[comp], os.path.join(state_dir, comp + ".json")
        if not os.path.exists(path):
            row.update(status="seed", prev="(new)", proposed=seedvs[comp], cls="seed",
                       reasons=[f"{len(surface)} parts"], surface=surface, path=path)
            rows.append(row)
            continue
        with open(path) as f:
            st = json.load(f)
        cls, reasons = _classify(st["parts"], surface)
        if cls == "none":
            row.update(status="clean", prev=st["version"], proposed=st["version"], cls="none", reasons=[])
        else:
            row.update(status="changed", prev=st["version"], proposed=_bump(st["version"], cls),
                       cls=cls, reasons=[r for _, r in reasons], surface=surface, path=path, state=st)
        rows.append(row)
    return rows


def _why(row):
    if row["status"] == "error":
        return "probe error: " + row["detail"]
    rs = row.get("reasons") or []
    return "—" if not rs else rs[0] + (f"  (+{len(rs) - 1} more)" if len(rs) > 1 else "")


def _report(rows):
    w = max([len(r["comp"]) for r in rows] + [9])
    print(_paint("1;33", f"{'component'.ljust(w)}  {'current':>8}  {'proposed':>8}  change     why"))
    for r in sorted(rows, key=lambda x: x["comp"]):  # display sorted by name
        cur = r.get("prev", "?") if r["status"] != "error" else "?"
        prop = r.get("proposed", "?") if r["status"] != "error" else "?"
        tag = {"clean": "—", "changed": r.get("cls", "").upper(), "seed": "seed", "error": "ERROR"}[r["status"]]
        print(f"{r['comp'].ljust(w)}  {str(cur):>8}  {str(prop):>8}  {tag:<9}  {_why(r)}")


def _apply(rows, args):
    n = 0
    for r in rows:
        if r["status"] == "seed":
            _write_state(r["path"], {"version": r["proposed"], "parts": r["surface"],
                                     "history": [{"version": r["proposed"], "class": "seed", "reasons": r["reasons"]}]})
            print(f"{r['comp']}  seeded {r['proposed']}")
            n += 1
        elif r["status"] == "changed":
            cls, note = r["cls"], None
            if r["comp"] in args.breaking and SEV[cls] < SEV["breaking"]:
                note, cls = f"escalated {cls}->breaking", "breaking"
            elif r["comp"] in args.additive and cls == "breaking":
                if not args.reason:
                    sys.exit(f"downgrading {r['comp']} breaking->additive requires --reason")
                note, cls = f"downgraded breaking->additive: {args.reason}", "additive"
            newver = _bump(r["prev"], cls)
            entry = {"version": newver, "class": cls, "reasons": r["reasons"]}
            if note:
                entry["note"] = note
            st = r["state"]
            st["version"], st["parts"] = newver, r["surface"]
            st["history"].append(entry)
            _write_state(r["path"], st)
            print(f"{r['comp']}  {r['prev']} -> {newver}  {cls.upper()}" + (f"  ({note})" if note else ""))
            n += 1
    return n


def _plan_filtered(state_dir, seed_version, components):
    """Plan, then filter + report; returns (rows, errors, pending)."""
    rows = _plan(state_dir, seed_version)
    if components:
        known = {r["comp"] for r in rows}
        unknown = [c for c in components if c not in known]
        if unknown:
            sys.exit(f"unknown component(s): {', '.join(unknown)} (known: {', '.join(sorted(known))})")
        rows = [r for r in rows if r["comp"] in set(components)]
    _report(rows)
    errors = [r for r in rows if r["status"] == "error"]
    pending = [r for r in rows if r["status"] in ("changed", "seed")]
    return rows, errors, pending


def cmd_show(argv):
    p = argparse.ArgumentParser(prog="version show",
                                description="Show version drift; bump the changed components on confirm — or --check to only report (exit non-zero on drift).")
    p.add_argument("components", nargs="*", help="limit to these components (default: all)")
    p.add_argument("-c", "--check", action="store_true", help="report only; exit non-zero on drift, never apply (CI / gates)")
    p.add_argument("-y", "--yes", action="store_true", help="apply without asking")
    p.add_argument("--breaking", action="append", default=[], metavar="COMP", help="force a component to breaking")
    p.add_argument("--additive", action="append", default=[], metavar="COMP", help="downgrade to additive (needs --reason)")
    p.add_argument("--reason", help="justification for a downgrade")
    p.add_argument("--state-dir", default="versions", help=argparse.SUPPRESS)
    p.add_argument("--seed-version", default="1.0.0", help=argparse.SUPPRESS)
    args = p.parse_args(argv)
    rows, errors, pending = _plan_filtered(args.state_dir, args.seed_version, args.components)
    print()
    if errors:
        print(f"{len(errors)} probe error(s) — fix the probe(s) first.")
        return 2
    if not pending:
        print("all components up to date.")
        return 0
    if args.check:
        print(f"{len(pending)} component(s) drifted — run ./version show to bless.")
        return 1
    print(f"{len(pending)} component(s) need a bump.")
    if args.yes:
        do_apply = True
    elif sys.stdin.isatty():
        try:
            do_apply = input("apply? [y/N] ").strip().lower().startswith("y")
        except (EOFError, KeyboardInterrupt):
            do_apply = False
    else:
        print("re-run in a terminal to apply, or `./version show --yes`")
        return 1
    if not do_apply:
        print("skipped — no versions changed.")
        return 1
    _apply(rows, args)
    print(f"applied {len(pending)} component(s).")
    return 0


def cmd_deploy(argv):
    p = argparse.ArgumentParser(prog="version deploy",
                                description="Version-gate a component (bump if drifted), then run its deploy for an env.")
    p.add_argument("env", nargs="?", default="stgn", help="target environment (default: stgn)")
    p.add_argument("components", nargs="*", help="components to deploy (default: all with a deploy for this env)")
    p.add_argument("-n", "--dry-run", action="store_true", help="list what would deploy (+ drift) without gating or deploying")
    p.add_argument("-y", "--yes", action="store_true", help="bump without asking")
    p.add_argument("--state-dir", default="versions", help=argparse.SUPPRESS)
    p.add_argument("--seed-version", default="1.0.0", help=argparse.SUPPRESS)
    p.add_argument("--breaking", action="append", default=[], metavar="COMP", help="force a component to breaking")
    p.add_argument("--additive", action="append", default=[], metavar="COMP", help="downgrade to additive (needs --reason)")
    p.add_argument("--reason", help="justification for a downgrade")
    args = p.parse_args(argv)

    reg_path = os.path.join(args.state_dir, "registry.json")
    if not os.path.exists(reg_path):
        sys.exit(f"no registry at {reg_path}")
    with open(reg_path) as f:
        registry = json.load(f)
    if args.components:
        unknown = [c for c in args.components if c not in registry]
        if unknown:
            sys.exit(f"unknown component(s): {', '.join(unknown)}")

    def deploy_cmd(comp):
        return (registry.get(comp, {}).get("deploy") or {}).get(args.env)

    targets = args.components or [c for c in sorted(registry) if deploy_cmd(c)]
    if not targets:
        print(f"no components have a '{args.env}' deploy — nothing to do.")
        return 0

    rows = {r["comp"]: r for r in _plan(args.state_dir, args.seed_version)}
    for comp in targets:
        cmd = deploy_cmd(comp)
        if not cmd:
            kind = registry.get(comp, {}).get("kind", "library")
            why = "library (prod-only)" if kind == "library" and args.env != "prod" else f"no '{args.env}' deploy"
            print(f"{comp}: {why} — skipping.")
            continue
        row = rows.get(comp)
        if row and row["status"] == "error":
            print(f"{comp}: probe error: {row.get('detail')} — aborting.")
            return 2
        if args.dry_run:  # show target + drift, deploy nothing (safe preview)
            if row and row["status"] in ("changed", "seed"):
                state = f"DRIFT {row.get('prev')}→{row['proposed']} ({row.get('cls')})"
            else:
                state = f"clean @ {row.get('prev', '?') if row else '?'}"
            print(f"{comp}: would deploy to {args.env}  [{state}]  via: {cmd}")
            continue
        if row and row["status"] in ("changed", "seed"):  # gate: bless the drift before deploying
            print(f"{comp}: surface drifted → {row.get('prev')} -> {row['proposed']} ({row.get('cls')})")
            for reason in (row.get("reasons") or [])[:5]:
                print(f"    - {reason}")
            if args.yes:
                do = True
            elif sys.stdin.isatty():
                do = input(f"bump {comp} to {row['proposed']} and deploy to {args.env}? [y/N] ").strip().lower().startswith("y")
            else:
                print(f"{comp}: drifted — re-run in a terminal or pass --yes to bump. Aborting.")
                return 1
            if not do:
                print(f"{comp}: not bumped — aborting deploy.")
                return 1
            _apply([row], args)
        print(f"{comp}: deploying to {args.env} …")
        sys.stdout.flush()  # so the deploy command's output follows our line, not precedes it
        rc = subprocess.run(cmd, shell=True).returncode
        if rc != 0:
            print(f"{comp}: deploy failed (rc={rc}).")
            return rc
        print(f"{comp}: deployed to {args.env}.")
    return 0


def cmd_rebase(argv):
    p = argparse.ArgumentParser(prog="version rebase",
                                description="Rewrite a component's golden from the current probe at its CURRENT version (no bump). "
                                            "For probe/tool changes that alter the golden's representation, not the contract.")
    p.add_argument("components", nargs="*", help="limit to these components (default: all)")
    p.add_argument("--force", action="store_true", help="rebase even if the drift is breaking (normally: use apply)")
    p.add_argument("--state-dir", default="versions", help=argparse.SUPPRESS)
    p.add_argument("--seed-version", default="1.0.0", help=argparse.SUPPRESS)
    args = p.parse_args(argv)
    rows, errors, pending = _plan_filtered(args.state_dir, args.seed_version, args.components)
    print()
    if errors:
        print(f"{len(errors)} probe error(s) — fix the probe(s) first.")
        return 2
    if not pending:
        print("nothing to re-baseline — all components up to date.")
        return 0
    breaking = [r for r in pending if r.get("cls") == "breaking"]
    if breaking and not args.force:
        names = ", ".join(r["comp"] for r in breaking)
        print(f"refusing: {names} have BREAKING drift — that's a real contract change; use ./version show (or --force to absorb anyway).")
        return 1
    n = 0
    for r in pending:
        if r["status"] != "changed":  # only re-baseline an existing golden; seed with apply
            print(f"{r['comp']}: not seeded — use ./version show; skipping.")
            continue
        st = r["state"]
        st["parts"] = r["surface"]  # keep version, adopt the new representation
        st["history"].append({"version": st["version"], "class": "rebaseline",
                               "reasons": [f"representation refresh ({len(r['reasons'])} change(s))"]})
        _write_state(r["path"], st)
        print(f"{r['comp']}: re-baselined at {st['version']} (no bump).")
        n += 1
    print(f"re-baselined {n} component(s).")
    return 0


def cmd_live(argv):
    p = argparse.ArgumentParser(prog="version live",
                                description="Show versions in three tables — services (stgn+prod), contracts "
                                            "(stgn+prod, 'lo <-> hi' when the two carrier sides diverge), libraries (prod).")
    p.add_argument("--state-dir", default="versions", help=argparse.SUPPRESS)
    args = p.parse_args(argv)
    reg_path = os.path.join(args.state_dir, "registry.json")
    if not os.path.exists(reg_path):
        sys.exit(f"no registry at {reg_path}")
    with open(reg_path) as f:
        registry = json.load(f)

    tty = sys.stdout.isatty()

    def paint(code, s):
        return f"\033[{code}m{s}\033[0m" if tty else s

    def local(comp):
        path = os.path.join(args.state_dir, comp + ".json")
        return json.load(open(path)).get("version", "—") if os.path.exists(path) else "—"

    def live(comp, env):  # each `live.<env>` command prints the deployed version (empty = n/a)
        cmd = (registry.get(comp, {}).get("live") or {}).get(env)
        if not cmd:
            return "—"
        return subprocess.run(cmd, shell=True, capture_output=True, text=True).stdout.strip() or "—"

    def contract_cell(comp, env):
        """A contract's version in an env: read it at EACH carrier workload's deployed commit; if the two
        sides diverge, render 'lo <-> hi' (yellow = minor/patch drift, red = major/incompatible)."""
        carriers = (registry.get(comp, {}).get("carriers") or {})
        vers = []
        for workload in carriers.values():
            r = subprocess.run(["script/live-version.sh", workload, env, comp], capture_output=True, text=True)
            vers.append(r.stdout.strip())
        return _contract_cell(vers)

    def render(title, header, rows):  # rows: [(label, [(text, colorcode|None), ...])]
        if not rows:
            return
        w = [max([len(str(r[1][i][0])) for r in rows] + [len(header[i + 1])]) for i in range(len(header) - 1)]
        lw = max([len(r[0]) for r in rows] + [len(header[0])])
        print(paint("1;33", title))
        print(paint("1;33", header[0].ljust(lw)) + "".join("  " + paint("1;33", header[i + 1].rjust(w[i])) for i in range(len(w))))
        for label, cells in rows:
            line = label.ljust(lw)
            for i, (text, code) in enumerate(cells):
                s = str(text).rjust(w[i])
                line += "  " + (paint(code, s) if code else s)
            print(line)

    def plain_rows(comps, envs):
        return [(c, [(local(c), None)] + [(live(c, e), None) for e in envs]) for c in comps]

    services = sorted(c for c in registry if registry[c].get("kind") == "service")
    contracts = sorted(c for c in registry if registry[c].get("kind") == "contract")
    libraries = sorted(c for c in registry if registry[c].get("kind") not in ("service", "contract"))
    render("services", ["component", "local", "stgn", "prod"], plain_rows(services, ["stgn", "prod"]))
    if contracts:
        print()
        rows = [(c, [(local(c), None), contract_cell(c, "stgn"), contract_cell(c, "prod")]) for c in contracts]
        render("contracts", ["component", "local", "stgn", "prod"], rows)
    if libraries:
        print()
        render("libraries", ["component", "local", "prod"], plain_rows(libraries, ["prod"]))
    return 0


def _help():
    tty = sys.stdout.isatty()

    def paint(code, s):
        return f"\033[{code}m{s}\033[0m" if tty else s

    cmds = [
        ("show", "[comp…] [--check]", "report drift; bump on confirm — or --check to only report (exit non-zero on drift)"),
        ("deploy", "<env> [comp…] [-n]", "gate (bump if drifted) then deploy for <env>; -n/--dry-run previews targets"),
        ("rebase", "[comp…]", "rewrite the golden at the current version, no bump (after a probe/tool change)"),
        ("live", "", "show versions in two tables — services (local/stgn/prod) and libraries (local/prod)"),
    ]
    print("Derive each component's semver from its public surface (API/wire/deps), not by hand; deploys are gated on it.")
    print(paint("1;33", "Usage:") + " ./version " + paint("2", "<command> [options]"))
    print(paint("1;33", "Commands:"))
    for name, spec, desc in cmds:
        print(f"  {paint('1;36', name.ljust(6))}  {paint('2', spec.ljust(18))}  {desc}")


def main(argv):
    commands = {"show": cmd_show, "deploy": cmd_deploy,
                "rebase": cmd_rebase, "live": cmd_live}
    if not argv or argv[0] in ("-h", "--help", "help"):
        _help()
        return 0
    if argv[0] not in commands:
        print(f"unknown command: {argv[0]!r}\n", file=sys.stderr)
        _help()
        return 2
    return commands[argv[0]](argv[1:])


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
