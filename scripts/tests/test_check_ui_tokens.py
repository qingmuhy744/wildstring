"""Catch new literals, accidental exemptions, and deletion masking an unrelated addition."""

import json
import runpy
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[2]
CHECK = runpy.run_path(str(ROOT / "scripts/check_ui_tokens.py"))
WEB_DEPS = ROOT / "frontend/web/node_modules/prettier"
UI = "java/com/wildstring/app/ui"


@pytest.mark.skipif(not WEB_DEPS.is_dir(), reason="Web parser needs the Web dependencies")
def test_web_source(tmp_path):
    sources = {
        "page.css": """
            /* .comment {height: 55px} */
            #abc { content: "#fff"; background: url(#ddd); height: 100%; line-height: 44px }
            .ok { min-height: 44px; height: calc(100dvh - 32px); border-radius: var(--radius);
                  transition: transform var(--motion); transition: none !important; }
            .bad { height: 42px; border-radius: 7px; border-top-left-radius: 30%; transition:
                opacity 110ms var(--ease); color: var(--fg, #abc8) }
        """,
        "page.tsx": """
            // <dialog> openModalDialog(el);
            const text = '<select>';
            const ok = <svg height="45"><rect fill="url(#abc)" height={40} /></svg>;
            function Page() {
                openModalDialog /*comment*/ (el);
                return <dialog><select
                  value={value} style={{height: 38, borderRadius: '5px', color: '#012ABC'}}/>
                  <motion.div transition={{duration: .2}} className="h-[32px]" />
                </dialog>;
            }
        """,
        "ui/tokens.css": ":root { --accent: #bbb } .bad { color: #fff }",
        "ui/overlays.tsx": """
            function ModalShell() {openModalDialog(el); return <dialog><select/></dialog>}
            function Other() {return <dialog/>}
        """,
        "ui/motion.ts": "const config = {transition: {duration: .1}, borderRadius: 4};",
        "example.spec.tsx": "const example = <select/>;",
    }
    for name, content in sources.items():
        path = tmp_path / name
        path.parent.mkdir(exist_ok=True, parents=True)
        path.write_text(content)
    findings = CHECK["web_findings"](tmp_path)
    by_file = {
        name: [rule.split(" @ ")[0] for file, _, rule in findings if file == name]
        for name in sources
    }
    assert by_file["page.css"] == [
        "height: 42px",
        "border-radius: 7px",
        "border-top-left-radius: 30%",
        "transition: opacity 110ms var(--ease)",
        "color: #abc8",
    ]
    assert by_file["page.tsx"] == [
        "openModalDialog(el)",
        "<dialog>",
        "<select> value={value}",
        "height: 38px",
        "border-radius: 5px",
        "color: #012ABC",
        "transition: {duration:.2}",
        "height: 32px",
    ]
    assert by_file["ui/tokens.css"] == ["color: #fff"]
    assert by_file["ui/overlays.tsx"] == ["<select>", "<dialog>"]
    assert by_file["ui/motion.ts"] == ["border-radius: 4px"]
    assert not by_file["example.spec.tsx"]


@pytest.mark.skipif(not WEB_DEPS.is_dir(), reason="Web parser needs the Web dependencies")
def test_selector_identity_survives_reformat_but_not_replacement(tmp_path):
    def scan(css):
        (tmp_path / "page.css").write_text(css)
        (result,) = CHECK["web_findings"](tmp_path)
        return result[2]

    before = scan(".a > button, .b {height: 40px;}")
    assert scan(".b, .a>button {height: /*size*/ \n40px}") == before
    assert scan(".b, .other { height: 40px }") != before


def test_android_source():
    sample = '''
        import androidx.compose.animation.core.tween as custom
        // tween(200)
        val text = """spring()""" /* Color(0xFF000000) */
        fun Page() {
            val c = Color(0xFF_aa_bb_cc)
            val art = Color(0xff000000.toInt() or brush.color)
            Modifier.height(coverHeight).heightIn(min = 5.dp)
                .height(40.dp).clip(RoundedCornerShape(8.dp))
            custom <Float> /* curve */ (120); spring(stiffness = 500f)
        }
    '''
    scan = CHECK["kotlin_findings"]
    hits = list(scan(f"{UI}/Page.kt", sample))
    assert [line for _, line, _ in hits] == [6, 7, 9, 9, 10, 10]
    assert len(list(scan(f"{UI}/designsystem/WildStringMotion.kt", sample))) == 4
    assert len(list(scan(f"{UI}/designsystem/WildStringColors.kt", sample))) == 4
    assert len(list(scan(f"{UI}/designsystem/WildStringShapes.kt", sample))) == 5
    assert len(list(scan("other/WildStringShapes.kt", sample))) == 6


def test_tighten_rejects_substitution_and_duplicates(tmp_path, capsys):
    check = CHECK["check"]
    scan = CHECK["kotlin_findings"]
    path = "ui/Card.kt"
    original = list(scan(path, "fun A() = tween(120)"))
    baseline = tmp_path / "baseline.json"
    baseline.write_text(json.dumps({path: {original[0][2]: 1}}))
    assert check(list(scan(path, "\nfun A() = tween ( /* ms */ 120 )")), baseline) == 0
    for change in [
        "fun A() = tween(130)",
        "fun B() = tween(120)",
        "fun A() {tween(120); tween(120)}",
    ]:
        assert check(list(scan(path, change)), baseline, tighten=True) == 1
        assert "Card.kt:1" in capsys.readouterr().err
    assert check(original, baseline) == 0
    assert check([], baseline) == 1
    assert check([], baseline, tighten=True) == 0
    assert json.loads(baseline.read_text()) == {}
    assert check(original, baseline, tighten=True) == 1


def test_navigation_may_only_hold_an_outgoing_scene_in_shared_motion():
    scan = CHECK["kotlin_findings"]
    source = """
        // ExitTransition.KeepUntilTransitionsFinished
        val help = "KeepUntilTransitionsFinished"
        fun EnterPage() = fadeIn() togetherWith ExitTransition
            .KeepUntilTransitionsFinished
    """
    [(file, line, rule)] = scan(f"{UI}/Page.kt", source)
    assert file.endswith("Page.kt") and line == 5
    assert "KeepUntilTransitionsFinished" in rule
    assert list(scan("other/WildStringMotion.kt", source))
    assert list(
        scan(
            f"{UI}/Page.kt",
            "import androidx.compose.animation.ExitTransition.KeepUntilTransitionsFinished as keep",
        )
    )
    shared = "fun enter() = slideInHorizontally() togetherWith ExitTransition.KeepUntilTransitionsFinished"
    assert not list(scan(f"{UI}/designsystem/WildStringMotion.kt", shared))


def test_builtin_favorites_use_vector_artwork(tmp_path):
    web = tmp_path / CHECK["WEB"] / "art.tsx"
    android = tmp_path / CHECK["ANDROID"] / "res/values/strings.xml"
    for path in (web, android):
        path.parent.mkdir(parents=True)
    web.write_text('<Artwork entityId="likes" kind="favorite" />\n<span>♥</span>')
    android.write_text('<string name="likes">❤️ 我喜欢</string>')
    assert [(file, line) for file, line, _ in CHECK["artwork_findings"](tmp_path)] == [
        (web.relative_to(tmp_path).as_posix(), 2),
        (android.relative_to(tmp_path).as_posix(), 1),
    ]


@pytest.mark.skipif(not WEB_DEPS.is_dir(), reason="Web parser needs the Web dependencies")
def test_web_forbids_brightness_filter_and_ungated_hover(tmp_path):
    (tmp_path / "buttons.css").write_text("""
        button:active { filter: brightness(0.9); }
        button:hover { background: var(--bg-hover); }
        @media (hover: hover) and (pointer: fine) {
            button:hover { background: var(--bg-hover); }
        }
    """)
    rules = [rule.split(" @ ")[0] for _, _, rule in CHECK["web_findings"](tmp_path)]
    assert rules == ["filter: brightness(0.9)", "ungated :hover"]
