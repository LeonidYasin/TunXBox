"""Apply the reviewed SOCKS outbound domain_resolver patch only to the exact pinned source; never reset local changes."""
import json
import pathlib
import sys

HERE = pathlib.Path(__file__).resolve().parent
if str(HERE) not in sys.path:
    sys.path.insert(0, str(HERE))

import apply_reality_hybrid


if __name__ == "__main__":
    source = pathlib.Path(sys.argv[1]) if len(sys.argv) == 2 else HERE.parents[2].parent / "sing-box"
    changed = apply_reality_hybrid.apply(
        source,
        json.loads((HERE / "socks-domain-resolver.json").read_text()),
        HERE / "socks-domain-resolver.patch",
    )
    print("Pinned SOCKS domain resolver patch verified" + (" and applied" if changed else " (already applied)"))
