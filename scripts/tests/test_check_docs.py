"""A local plan may wait for review, but a delivery PR must retire it."""

from pathlib import Path


def test_completed_plan_lifecycle(tmp_path, monkeypatch):
    monkeypatch.syspath_prepend(str(Path(__file__).resolve().parents[1]))
    import check_docs

    monkeypatch.setattr(check_docs, "ROOT", tmp_path)
    folder = tmp_path / "docs/plans"
    folder.mkdir(parents=True)
    for name, status in {
        "README": "# 示例",
        "active": "状态：已确认",
        "implemented": "状态：已实施",
        "delivered": "状态：已交付于 PR #12",
    }.items():
        (folder / f"{name}.md").write_text(status)
    files = sorted(folder.glob("*.md"))
    local = check_docs.check_states(files)
    assert len(local) == 1 and "delivered.md" in local[0]
    landing = check_docs.check_states(files, landing=True)
    assert len(landing) == 2 and "implemented.md" in landing[1]
