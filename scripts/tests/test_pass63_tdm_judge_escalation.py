import sys
from pathlib import Path
import pytest

SCRIPTS_DIR = Path(__file__).resolve().parents[1]
if str(SCRIPTS_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPTS_DIR))

import sovereign_host_bridge as bridge  # noqa: E402


def test_select_judge_agy_models_asymmetric_escalation():
    # Author Neon (Medium) -> Judge Neon (High), stepping UP to Carbon (Medium)
    assert bridge.select_judge_agy_models("Gemini Neon (High)", "Gemini Neon (Medium)") == [
        "Gemini Neon (High)",
        "Gemini Carbon (Medium)",
    ]
    # Author Neon (High) -> Judge MUST step above author to Carbon (Medium) -> Carbon (High), never downgrade
    assert bridge.select_judge_agy_models("Gemini Neon (High)", "Gemini Neon (High)") == [
        "Gemini Carbon (Medium)",
        "Gemini Carbon (High)",
    ]
    # Author Carbon (Medium) -> Judge MUST step above author to Carbon (High)
    assert bridge.select_judge_agy_models("Gemini Neon (High)", "Gemini Carbon (Medium)") == [
        "Gemini Carbon (High)",
    ]
    # Author Carbon (High) -> Judge stays at top rung Carbon (High)
    assert bridge.select_judge_agy_models("Gemini Carbon (Medium)", "Gemini Carbon (High)") == [
        "Gemini Carbon (High)",
    ]


def test_select_judge_agy_models_enforces_floor_and_bans_claude():
    # Even if caller asks for Neon (Medium) or Hydrogen (Low), blind judge floor is Neon (High)
    assert bridge.select_judge_agy_models("Gemini Neon (Medium)", "")[0] == "Gemini Neon (High)"
    assert bridge.select_judge_agy_models("Gemini Hydrogen (Low)", "")[0] == "Gemini Neon (High)"

    # Claude remains strictly prohibited
    with pytest.raises(ValueError):
        bridge.select_judge_agy_models("Claude Opus 5.5", "Gemini Neon (Medium)")
