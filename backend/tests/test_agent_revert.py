from wildstring.agent_revert import _conflict_error


def test_revert_conflicts_keep_first_details_in_encounter_order():
    first = {"object_id": "b", "reason": "version_conflict", "actual_version": 2}
    other_track = {"object_id": "a", "reason": "version_conflict"}
    other_reason = {"object_id": "b", "reason": "track_unavailable"}
    error = _conflict_error([first, other_track, {**first, "actual_version": 3}, other_reason])
    assert error.status_code == 409
    assert error.detail["conflicts"] == [first, other_track, other_reason]
