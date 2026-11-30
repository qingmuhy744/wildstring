"""Visibility checks shared by book routes and batch operations."""

from fastapi import HTTPException

VISIBLE = """(
    ? = 'owner' OR l.default_access = 'all' OR EXISTS (
        SELECT 1 FROM book_library_access a WHERE a.user_id=? AND a.library_id=l.id
    )
)"""


def book_record(db, identity, user):
    row = db.execute(
        f"""SELECT b.*, l.managed_root, l.storage_backend FROM books b JOIN book_libraries l ON l.id=b.library_id
        WHERE b.id=? AND {VISIBLE}""",  # nosec B608
        (identity, user["profile"], user["id"]),
    ).fetchone()
    if row is None:
        raise HTTPException(404, "book_not_found")
    return row


def library_record(db, identity, user):
    row = db.execute(
        f"SELECT l.* FROM book_libraries l WHERE l.id=? AND {VISIBLE}",  # nosec B608
        (identity, user["profile"], user["id"]),
    ).fetchone()
    if row is None:
        raise HTTPException(404, "book_library_not_found")
    return row
