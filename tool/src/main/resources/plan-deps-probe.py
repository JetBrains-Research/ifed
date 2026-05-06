import sys, json, importlib.metadata
try:
    import plan  # noqa: F401
except Exception as e:
    print(f"FAIL:{type(e).__name__}:{e}", file=sys.stderr)
    sys.exit(2)
pkgs = importlib.metadata.packages_distributions()
used = set()
for mod in list(sys.modules.keys()):
    for p in pkgs.get(mod.split('.')[0], []):
        try:
            used.add((p, importlib.metadata.version(p)))
        except importlib.metadata.PackageNotFoundError:
            pass
print(json.dumps(sorted([list(t) for t in used])))
