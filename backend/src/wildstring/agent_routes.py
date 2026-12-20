"""Authenticated UI routes and an independently scoped tool transport."""

import json
from typing import Annotated, Literal
from uuid import uuid4

from fastapi import APIRouter, Body, Depends, HTTPException, Query, Request, Response

from wildstring.agent_book_curation import curation_job, generate, generate_rule, start_batch
from wildstring.agent_book_models import CurateBatchRequest, GenerateBookCuration, GenerateBookRule
from wildstring.agent_common import SCOPES, AgentInputError, tool_definitions
from wildstring.agent_models import (
    ApplicationPolicy,
    Apply,
    AssistantPreferences,
    Connection,
    ConversationCreate,
    ConversationRename,
    CredentialCreate,
    DraftCreate,
    DraftPatch,
    DraftRevertBatch,
    EndpointPolicy,
    Inspection,
    Memory,
    MessageCreate,
    NotificationPreferences,
    NotificationRead,
    ReadAll,
    ReaderAskCreate,
    Retry,
    RetryRunInput,
    Schedule,
    SearchSettings,
    TargetState,
    TelegramCreate,
    Verify,
    Version,
)
from wildstring.agent_review import ReviewAccept, ReviewReject


def page(items, limit=100, offset=0):
    return {
        "items": items[offset : offset + limit],
        "total": len(items),
        "limit": limit,
        "offset": offset,
    }


def agent_router(service):
    router = APIRouter(prefix="/api/v1/agent", tags=["agent"])

    def session(request: Request):
        actor = service.actor(request, session_only=True)
        if request.method not in {"GET", "HEAD", "OPTIONS"}:
            service.auth.require_client(request)
        return actor

    def revert_session(request: Request):
        if request.headers.get("authorization"):
            raise HTTPException(403, "draft_revert_session_required")
        return session(request)

    def transport_actor(request: Request):
        return service.actor(request)

    @router.get("/capabilities")
    def capabilities(actor: Annotated[object, Depends(transport_actor)]):
        return {
            "version": 1,
            "scopes": list(SCOPES),
            "tools": tool_definitions(),
            "features": {
                "drafts": True,
                "draft_accept_and_apply": True,
                "draft_revert": True,
                "automatic_application": True,
                "notifications": True,
                "telegram": True,
                "inspections": True,
                "schedules": True,
                "assistant": True,
                "research": True,
                "context_summary": True,
                "long_term_memory": True,
            },
            "profile": actor.profile,
        }

    @router.get("/tools")
    def tools(actor: Annotated[object, Depends(transport_actor)]):
        return {"tools": service.tool_catalog(actor)}

    @router.post("/tools/{name}")
    def tool(
        name: str,
        request: Request,
        actor: Annotated[object, Depends(transport_actor)],
        arguments: object = Body(...),
    ):
        if not actor.credential_id:
            service.auth.require_client(request)
        trace_id = getattr(request.state, "trace_id", None) or uuid4().hex
        try:
            result = service.execute_tool(actor, name, arguments)
        except AgentInputError as error:
            if error.issues:
                headers = {
                    "X-Wildstring-Input-Issues": json.dumps(
                        error.issues, ensure_ascii=True, separators=(",", ":")
                    )
                }
                raise HTTPException(
                    error.status_code, detail=error.detail, headers=headers
                ) from None
            raise
        service.log("agent.tool.executed", actor, trace_id=trace_id, tool=name)
        return {"result": result, "trace_id": trace_id}

    @router.get("/credentials")
    def credentials(
        actor: Annotated[object, Depends(session)],
        limit: int = Query(50, ge=1, le=100),
        offset: int = Query(0, ge=0, le=1000000),
    ):
        return page(service.credentials(actor), limit, offset)

    @router.post("/credentials")
    def create_credential(body: CredentialCreate, actor: Annotated[object, Depends(session)]):
        return service.create_credential(actor, body)

    @router.delete("/credentials/{identity}")
    def revoke_credential(identity: str, actor: Annotated[object, Depends(session)]):
        return service.revoke_credential(actor, identity)

    @router.get("/application-policy")
    def application_policy(actor: Annotated[object, Depends(session)]):
        return service.application_policy(actor)

    @router.put("/application-policy")
    def save_application_policy(
        body: ApplicationPolicy, actor: Annotated[object, Depends(session)]
    ):
        return service.save_application_policy(actor, body)

    @router.get("/metadata-review/albums")
    def review_albums(
        actor: Annotated[object, Depends(session)],
        limit: int = Query(100, ge=1, le=100),
        offset: int = Query(0, ge=0, le=1000000),
    ):
        return service.review_albums(actor, limit, offset)

    @router.get("/metadata-review")
    def metadata_review(
        actor: Annotated[object, Depends(session)],
        album_id: str | None = Query(None, max_length=128),
        track_id: str | None = Query(None, max_length=128),
        batch_id: str | None = Query(None, max_length=128),
        limit: int = Query(100, ge=1, le=500),
        offset: int = Query(0, ge=0, le=1000000),
    ):
        return service.review_page(actor, album_id, track_id, batch_id, limit, offset)

    @router.post("/metadata-review/accept")
    def accept_review(body: ReviewAccept, actor: Annotated[object, Depends(session)]):
        return service.accept_metadata_review(actor, body)

    @router.post("/metadata-review/reject")
    def reject_review(body: ReviewReject, actor: Annotated[object, Depends(session)]):
        return service.reject_metadata_review(actor, body)

    @router.post("/metadata-review/stale/purge")
    def purge_stale_review(actor: Annotated[object, Depends(session)]):
        return service.purge_stale(actor)

    @router.post("/metadata-review/cover")
    def review_cover(body: DraftCreate, actor: Annotated[object, Depends(session)]):
        if body.kind != "cover":
            raise HTTPException(422, "cover_required")
        return service.create_draft(actor, body, cover_preview=True)

    @router.post("/books/{book_id}/curation-draft")
    def generate_book_curation(
        book_id: str,
        body: GenerateBookCuration,
        request: Request,
        actor: Annotated[object, Depends(session)],
    ):
        trace = getattr(request.state, "trace_id", None) or uuid4().hex
        return generate(service, actor, book_id, body, trace)

    @router.post("/book-libraries/{library_id}/rule-draft")
    def rule_draft(
        library_id: str,
        body: GenerateBookRule,
        request: Request,
        actor: Annotated[object, Depends(session)],
    ):
        return generate_rule(
            service,
            actor,
            library_id,
            body,
            getattr(request.state, "trace_id", None) or uuid4().hex,
        )

    @router.post("/book-libraries/{library_id}/curate-batch", status_code=202)
    def curate_batch(
        library_id: str,
        body: CurateBatchRequest,
        request: Request,
        response: Response,
        actor: Annotated[object, Depends(session)],
    ):
        trace = getattr(request.state, "trace_id", None) or uuid4().hex
        result = start_batch(service, actor, library_id, body, trace)
        if result["status"] == "skipped_clean":
            response.status_code = 200
        return result

    @router.get("/book-curation-jobs/{job_id}")
    def get_curation_job(job_id: str, actor: Annotated[object, Depends(session)]):
        return curation_job(service, actor, job_id)

    @router.get("/drafts")
    def drafts(
        actor: Annotated[object, Depends(session)],
        limit: int = Query(50, ge=1, le=100),
        offset: int = Query(0, ge=0, le=1000000),
        status: str | None = Query(None, max_length=30),
    ):
        return service.drafts(actor, limit, offset, status)

    @router.post("/drafts")
    def create_draft(body: DraftCreate, actor: Annotated[object, Depends(session)]):
        return service.create_draft(actor, body)

    @router.get("/drafts/{identity}")
    def draft(identity: str, actor: Annotated[object, Depends(session)]):
        return service.draft(actor, identity)

    @router.get("/drafts/{identity}/cover-preview")
    def draft_cover(identity: str, actor: Annotated[object, Depends(session)]):
        from wildstring.library.artwork import CoverSelections

        actor.require("library:manage", admin=True)
        record = service.draft(actor, identity)
        if record["kind"] != "cover":
            raise HTTPException(404, "cover_draft_not_found")
        _, thumbnail = CoverSelections(service.providers).image(
            record["payload"].get("image_sha256")
        )
        return Response(
            thumbnail,
            media_type="image/jpeg",
            headers={
                "Cache-Control": "private, no-store",
                "Vary": "Cookie",
                "X-Content-Type-Options": "nosniff",
            },
        )

    @router.patch("/drafts/{identity}")
    def patch_draft(identity: str, body: DraftPatch, actor: Annotated[object, Depends(session)]):
        return service.patch_draft(actor, identity, body)

    @router.post("/drafts/{identity}/accept")
    def accept(identity: str, body: Apply, actor: Annotated[object, Depends(session)]):
        return service.accept_draft(actor, identity, body)

    @router.post("/drafts/{identity}/approve")
    def approve(identity: str, body: Version, actor: Annotated[object, Depends(session)]):
        return service.approve_draft(
            actor, identity, body.version, preview_digest=body.preview_digest
        )

    @router.post("/drafts/{identity}/reject")
    def reject(identity: str, body: Version, actor: Annotated[object, Depends(session)]):
        return service.approve_draft(actor, identity, body.version, reject=True)

    @router.post("/drafts/revert-batch")
    def revert_batch(body: DraftRevertBatch, actor: Annotated[object, Depends(revert_session)]):
        return service.revert_drafts_batch(actor, body.draft_ids)

    @router.post("/drafts/{identity}/apply")
    def apply(identity: str, body: Apply, actor: Annotated[object, Depends(session)]):
        return service.apply_draft(actor, identity, body)

    @router.post("/drafts/{identity}/revert")
    def revert(identity: str, body: Version, actor: Annotated[object, Depends(revert_session)]):
        return service.revert_draft(actor, identity, body.version)

    @router.get("/notifications")
    def notifications(
        actor: Annotated[object, Depends(session)],
        limit: int = Query(50, ge=1, le=100),
        offset: int = Query(0, ge=0, le=1000000),
        cursor: str | None = Query(None, max_length=128),
    ):
        return service.notifications(actor, limit=limit, offset=offset, cursor=cursor)

    @router.post("/notifications/read")
    def read(body: NotificationRead, actor: Annotated[object, Depends(session)]):
        return service.mark_read(actor, identities=body.ids)

    @router.post("/notifications/read-all")
    def read_all(body: ReadAll, actor: Annotated[object, Depends(session)]):
        return service.mark_read(actor, high_watermark=body.high_watermark)

    @router.get("/notification-preferences")
    def preferences(actor: Annotated[object, Depends(session)]):
        return service.preferences(actor)

    @router.put("/notification-preferences")
    def update_preferences(
        body: NotificationPreferences, actor: Annotated[object, Depends(session)]
    ):
        return service.set_preferences(actor, body)

    @router.get("/telegram-targets")
    def targets(
        actor: Annotated[object, Depends(session)],
        limit: int = Query(50, ge=1, le=100),
        offset: int = Query(0, ge=0, le=1000000),
    ):
        return page(service.targets(actor), limit, offset)

    @router.post("/telegram-targets")
    def create_target(body: TelegramCreate, actor: Annotated[object, Depends(session)]):
        return service.create_target(actor, body)

    @router.post("/telegram-targets/{identity}/verify-send")
    def verify_send(identity: str, actor: Annotated[object, Depends(session)]):
        return service.verify_send(actor, identity)

    @router.post("/telegram-targets/{identity}/verify")
    def verify(identity: str, body: Verify, actor: Annotated[object, Depends(session)]):
        return service.verify_target(actor, identity, body.code)

    @router.post("/telegram-targets/{identity}/test")
    def test_target(identity: str, actor: Annotated[object, Depends(session)]):
        target = service.target(actor, identity)
        if not target["verified"]:
            raise HTTPException(409, "telegram_target_unverified")
        with service.database.connect() as connection:
            lang_row = connection.execute(
                "SELECT language FROM users WHERE id=?", (actor.user_id,)
            ).fetchone()
            is_en = bool(lang_row and lang_row[0] == "en")
        test_text = (
            "WildString notification test: target verified. This message does not indicate any completed task."
            if is_en
            else "撒野通知测试：目标已验证。此消息不代表任何任务已完成。"
        )
        try:
            message_id = service.send_telegram(target, test_text)
        except HTTPException:
            raise
        except Exception as failure:
            raise HTTPException(502, getattr(failure, "code", "telegram_test_failed")) from None
        return {"ok": True, "message_id": message_id, "scope": "target_delivery"}

    @router.patch("/telegram-targets/{identity}")
    def update_target(identity: str, body: TargetState, actor: Annotated[object, Depends(session)]):
        return service.update_target(actor, identity, body)

    @router.delete("/telegram-targets/{identity}")
    def delete_target(identity: str, actor: Annotated[object, Depends(session)]):
        return service.delete_target(actor, identity)

    @router.get("/deliveries")
    def deliveries(
        actor: Annotated[object, Depends(session)],
        limit: int = Query(50, ge=1, le=100),
        offset: int = Query(0, ge=0, le=1000000),
    ):
        return service.deliveries(actor, limit, offset)

    @router.post("/deliveries/{identity}/retry")
    def retry(identity: str, body: Retry, actor: Annotated[object, Depends(session)]):
        return service.retry_delivery(actor, identity, body.acknowledge_unknown)

    @router.get("/tasks")
    def tasks(
        actor: Annotated[object, Depends(session)],
        limit: int = Query(50, ge=1, le=100),
        offset: int = Query(0, ge=0, le=1000000),
        summary: bool = False,
    ):
        return service.tasks(actor, limit, offset, summary=summary)

    @router.post("/tasks")
    def submit(body: Inspection, actor: Annotated[object, Depends(session)]):
        return service.submit_task(actor, body, manual=True)

    @router.get("/tasks/{identity}")
    def task(
        identity: str,
        actor: Annotated[object, Depends(session)],
        result_offset: int | None = Query(None, ge=0),
        group_by_issue: bool = False,
        issue: str | None = Query(None, max_length=64),
    ):
        return service.task(
            actor, identity, result_offset=result_offset, group_by_issue=group_by_issue, issue=issue
        )

    @router.post("/tasks/{identity}/cancel")
    def cancel(identity: str, actor: Annotated[object, Depends(session)]):
        return service.cancel_task(actor, identity)

    @router.post("/tasks/{identity}/resume")
    def resume(identity: str, actor: Annotated[object, Depends(session)]):
        return service.resume_task(actor, identity)

    @router.get("/schedules")
    def schedules(
        actor: Annotated[object, Depends(session)],
        limit: int = Query(50, ge=1, le=100),
        offset: int = Query(0, ge=0, le=1000000),
    ):
        return page(service.schedules(actor), limit, offset)

    @router.post("/schedules")
    def create_schedule(body: Schedule, actor: Annotated[object, Depends(session)]):
        return service.save_schedule(actor, body)

    @router.patch("/schedules/{identity}")
    def update_schedule(identity: str, body: Schedule, actor: Annotated[object, Depends(session)]):
        return service.save_schedule(actor, body, identity)

    @router.delete("/schedules/{identity}")
    def delete_schedule(identity: str, actor: Annotated[object, Depends(session)]):
        return service.delete_schedule(actor, identity)

    @router.get("/endpoint-policy")
    def endpoint_policy(actor: Annotated[object, Depends(session)]):
        actor.require("diagnostics:read", admin=True)
        return service.endpoint_policy()

    @router.put("/endpoint-policy")
    def save_policy(body: EndpointPolicy, actor: Annotated[object, Depends(session)]):
        return service.save_endpoint_policy(actor, body)

    @router.get("/connections")
    def connections(
        actor: Annotated[object, Depends(session)],
        limit: int = Query(50, ge=1, le=100),
        offset: int = Query(0, ge=0, le=1000000),
    ):
        return page(service.connections(actor), limit, offset)

    @router.post("/connections")
    def create_connection(body: Connection, actor: Annotated[object, Depends(session)]):
        return service.save_connection(actor, body)

    @router.patch("/connections/{identity}")
    def patch_connection(
        identity: str, body: Connection, actor: Annotated[object, Depends(session)]
    ):
        return service.save_connection(actor, body, identity)

    @router.delete("/connections/{identity}")
    def delete_connection(identity: str, actor: Annotated[object, Depends(session)]):
        return service.delete_connection(actor, identity)

    @router.post("/connections/{identity}/test")
    def test_connection(identity: str, actor: Annotated[object, Depends(session)]):
        return service.test_connection(actor, identity)

    @router.get("/search-settings")
    def search_settings(actor: Annotated[object, Depends(session)]):
        return service.search_settings(actor)

    @router.put("/search-settings")
    def save_search_settings(body: SearchSettings, actor: Annotated[object, Depends(session)]):
        return service.save_search_settings(actor, body)

    @router.post("/search-settings/test")
    def test_search(actor: Annotated[object, Depends(session)]):
        settings = service.search_settings(actor)
        sources = {}
        return service.research_tool(
            actor, settings, "search_web", {"query": "MusicBrainz music database"}, sources, None
        )

    @router.get("/memories")
    def memories(actor: Annotated[object, Depends(session)]):
        return page(service.memories(actor))

    @router.post("/memories")
    def create_memory(body: Memory, actor: Annotated[object, Depends(session)]):
        return service.save_memory(actor, body)

    @router.patch("/memories/{identity}")
    def update_memory(identity: str, body: Memory, actor: Annotated[object, Depends(session)]):
        return service.save_memory(actor, body, identity)

    @router.delete("/memories/{identity}")
    def delete_memory(identity: str, actor: Annotated[object, Depends(session)]):
        return service.delete_memory(actor, identity)

    @router.delete("/conversations/{identity}/summary")
    def clear_summary(identity: str, actor: Annotated[object, Depends(session)]):
        service.conversation(actor, identity)
        with service.database.connect(write=True) as db:
            db.execute("BEGIN IMMEDIATE")
            if db.execute(
                "SELECT 1 FROM agent_runs WHERE conversation_id=? AND status='running'", (identity,)
            ).fetchone():
                raise HTTPException(409, "conversation_busy")
            db.execute("DELETE FROM agent_contexts WHERE conversation_id=?", (identity,))
        return {"ok": True}

    @router.get("/assistant-preferences")
    def assistant_preferences(actor: Annotated[object, Depends(session)]):
        return service.assistant_preferences(actor)

    @router.put("/assistant-preferences")
    def save_assistant_preferences(
        body: AssistantPreferences, actor: Annotated[object, Depends(session)]
    ):
        return service.save_assistant_preferences(actor, body)

    @router.get("/conversations")
    def conversations(
        actor: Annotated[object, Depends(session)],
        scope: Literal["assistant", "book"] = "assistant",
        book_id: str | None = None,
        limit: int = Query(50, ge=1, le=100),
        offset: int = Query(0, ge=0, le=1000000),
    ):
        if scope == "assistant" and book_id is None:
            return page(service.conversations(actor), limit, offset)
        return page(service.conversations(actor, scope=scope, book_id=book_id), limit, offset)

    @router.post("/reader/ask")
    def reader_ask(body: ReaderAskCreate, actor: Annotated[object, Depends(session)]):
        return service.reader_ask(actor, body)

    @router.post("/conversations")
    def create_conversation(body: ConversationCreate, actor: Annotated[object, Depends(session)]):
        return service.create_conversation(actor, body)

    @router.get("/conversations/{identity}")
    def conversation(identity: str, actor: Annotated[object, Depends(session)]):
        return service.conversation(actor, identity)

    @router.delete("/conversations/{identity}")
    def delete_conversation(identity: str, actor: Annotated[object, Depends(session)]):
        return service.delete_conversation(actor, identity)

    @router.patch("/conversations/{identity}")
    def rename_conversation(
        identity: str, body: ConversationRename, actor: Annotated[object, Depends(session)]
    ):
        return service.rename_conversation(actor, identity, body)

    @router.delete("/conversations")
    def delete_conversations(
        actor: Annotated[object, Depends(session)],
        scope: Literal["assistant", "book"] = "assistant",
        book_id: str | None = None,
    ):
        if scope == "assistant" and book_id is None:
            return service.delete_conversation(actor)
        return service.delete_conversation(actor, scope=scope, book_id=book_id)

    def wants_events(request: Request, stream: str):
        return stream == "1" or any(
            item.partition(";")[0].strip().lower() == "text/event-stream"
            for item in request.headers.get("Accept", "").split(",")
        )

    @router.post("/conversations/{identity}/messages")
    def message(
        identity: str,
        body: MessageCreate,
        request: Request,
        actor: Annotated[object, Depends(session)],
        stream: str = "",
    ):
        return service.send_message(actor, identity, body, stream=wants_events(request, stream))

    @router.post("/conversations/{identity}/runs/{run_id}/retry")
    def retry_run(
        identity: str,
        run_id: str,
        body: RetryRunInput,
        request: Request,
        actor: Annotated[object, Depends(session)],
        stream: str = "",
    ):
        return service.retry_run(
            actor, identity, run_id, body, stream=wants_events(request, stream)
        )

    @router.get("/conversations/{identity}/runs/{run_id}/events")
    def run_events(
        identity: str,
        run_id: str,
        actor: Annotated[object, Depends(session)],
        after_seq: Annotated[int, Query(ge=0)] = 0,
    ):
        return service.conversation_events(actor, identity, run_id, after_seq)

    return router
