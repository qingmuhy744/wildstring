"""Create independently importable source plugin ZIPs from maintained adapter sources."""

import argparse
import ast
import importlib.util
import json
import sys
from pathlib import Path
from zipfile import ZIP_DEFLATED, ZipFile

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "backend/src"))


def package_plugin(module, tree, name: str, output_dir: Path) -> Path:
    plugin = getattr(module, name)()
    keep = (
        {"clean", "positive", "_load_qqmusic_client", name}
        if name == "QQPlugin"
        else {"clean", "positive", "bridge", name}
    )
    body = [
        node
        for node in tree.body
        if isinstance(node, ast.Import | ast.ImportFrom | ast.Assign)
        or isinstance(node, ast.FunctionDef | ast.ClassDef)
        and node.name in keep
    ]
    body.extend(
        ast.parse(f"""from lyric_formats import normalize_bundle
class Plugin({name}):
    def lyrics(self, context, candidate):
        raw = super().lyrics(context, candidate)
        raw["normalized"] = normalize_bundle(raw, self.manifest.id)
        return raw
""").body
    )
    adapter = ast.unparse(ast.fix_missing_locations(ast.Module(body=body, type_ignores=[])))
    path = output_dir / f"wildstring-{plugin.manifest.id}-{plugin.manifest.version}.zip"
    with ZipFile(path, "w", ZIP_DEFLATED) as archive:
        archive.writestr(
            "manifest.json",
            json.dumps(plugin.manifest.public(), ensure_ascii=False, indent=2),
        )
        archive.writestr("adapter.py", adapter + "\n")
        if plugin.manifest.id == "qqmusic":
            archive.write(ROOT / "plugins/qqmusic_client.py", "qqmusic_client.py")
            archive.writestr(
                "THIRD-PARTY-NOTICES.txt",
                "QQ Music plugin references and attributions:\n\n"
                "- QQMusicApi (https://github.com/L-1124/QQMusicApi, GPL-3.0-or-later)\n"
                "  Protocol endpoints, device fingerprint, and QIMEI conventions.\n\n"
                "- LDDC (https://github.com/chenmozhijin/LDDC, GPL-3.0-only, Copyright 2024 沉默の金)\n"
                "  and QQMusicDecoder (https://github.com/WXRIW/QQMusicDecoder)\n"
                "  Custom QRC Triple-DES decryption variant.\n",
            )
        elif plugin.manifest.id in {"kugou", "netease"}:
            runtime = ROOT / ".cache/source-runtimes"
            archive.write(runtime / (plugin.manifest.id + ".cjs"), "service.cjs")
            archive.write(
                runtime / (plugin.manifest.id + "-THIRD-PARTY-NOTICES.txt"),
                "THIRD-PARTY-NOTICES.txt",
            )
        archive.write(ROOT / "plugins/lyric_formats.py", "lyric_formats.py")
        archive.write(ROOT / "LICENSE", "LICENSE")
        runtime_note = (
            "Official image: Python 3.12 (self-contained pure-Python plugin, no external SDK required). Import and enable."
            if plugin.manifest.id == "qqmusic"
            else "Official image: Python 3.12 + Node 22. Import and enable; external service URL is optional."
        )
        archive.writestr(
            "README.txt",
            f"WildString source plugin API v2\nUpstream: {plugin.manifest.upstream}\nLicense: {plugin.manifest.license}\n{runtime_note}\nOnly metadata and lyrics; no audio download.\n",
        )
    return path


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--output-dir", type=Path, default=ROOT / "artifacts/source-plugins")
    args = parser.parse_args()
    source = ROOT / "plugins/community_adapters.py"
    spec = importlib.util.spec_from_file_location("community_adapters", source)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    tree = ast.parse(source.read_text())
    args.output_dir.mkdir(parents=True, exist_ok=True)
    for name in ("QQPlugin", "KuGouPlugin", "NeteasePlugin"):
        path = package_plugin(module, tree, name, args.output_dir)
        print(path.name)


if __name__ == "__main__":
    main()
