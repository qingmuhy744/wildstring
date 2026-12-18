"""Application factory and foundation health endpoints."""

import asyncio
import logging
import os
import sqlite3
import tempfile
from contextlib import asynccontextmanager, suppress
from pathlib import Path
from tempfile import TemporaryFile

from fastapi import FastAPI
from fastapi.responses import FileResponse, JSONResponse
from fastapi.staticfiles import StaticFiles
from starlette.routing import Route
from uvicorn.middleware.proxy_headers import ProxyHeadersMiddleware

from wildstring import get_app_version
from wildstring.agent_platform import AgentPlatform
from wildstring.auth import Auth
from wildstring.books.router import router as books_router
from wildstring.cast_hub import CastHub
from wildstring.catalog_gaps import catalog_gaps_router
from wildstring.config import Settings
from wildstring.database import Database
from wildstring.diagnostics import Diagnostics, RequestTrace, diagnostics_router, install_logging
from wildstring.library.access import LibraryAccess
from wildstring.library.api import library_router
from wildstring.library.catalog import LibraryCatalog
from wildstring.library.listening import listening_router
from wildstring.library.playlists import PlaylistStore, playlist_router
from wildstring.library.repository import LibraryRepository
from wildstring.library.transcoding import Transcoding
from wildstring.library.upload import MAX_AUDIO_BYTES
from wildstring.management import Management, management_router
from wildstring.mcp_http import HTTPMCP
from wildstring.mcp_oauth import MCPOAuth
from wildstring.mobile_experience import experience_router
from wildstring.podcast_artwork import artwork_router
from wildstring.podcast_identity_backfill import IdentityBackfill
from wildstring.podcast_search import PodcastSearch
from wildstring.podcasts import PodcastManager, podcast_router
from wildstring.providers import Providers
from wildstring.request_privacy import CallbackPrivacy, install_callback_filter
from wildstring.retention import retention_router
from wildstring.server_settings import ConnectionSecurity, ServerSettings
from wildstring.server_timing import ServerTiming
from wildstring.site_access import HostAllowlist, SiteAccess
from wildstring.storage.service import RemoteStorage

logger = logging.getLogger(__name__)


def _configure_temp_dir(data_dir: Path) -> None:
    """Keep multipart and tempfile spooling off undersized container tmpfs mounts."""
    configured = os.environ.get("TMPDIR", "").strip()
    if configured:
        with suppress(OSError):
            Path(configured).mkdir(mode=0o700, parents=True, exist_ok=True)
        tempfile.tempdir = None
        return
    tempfile.tempdir = None
    if not hasattr(os, "statvfs"):
        return
    try:
        current_tmp = Path(tempfile.gettempdir())
        tmp_stat = os.statvfs(current_tmp)
        data_stat = os.statvfs(data_dir)
    except OSError:
        return
    tmp_total = tmp_stat.f_blocks * tmp_stat.f_frsize
    tmp_avail = tmp_stat.f_bavail * tmp_stat.f_frsize
    data_avail = data_stat.f_bavail * data_stat.f_frsize
    if 0 < tmp_total < MAX_AUDIO_BYTES and data_avail > tmp_avail:
        fallback = data_dir / ".tmp"
        try:
            fallback.mkdir(mode=0o700, parents=True, exist_ok=True)
            with TemporaryFile(dir=fallback):
                pass
        except OSError:
            return
        os.environ["TMPDIR"] = str(fallback)
        tempfile.tempdir = None


def create_app(settings: Settings | None = None) -> FastAPI:
    install_callback_filter()
    current = settings if settings is not None else Settings()
    database = Database(current.data_dir)
    auth = Auth(database, current)
    repository = LibraryRepository(database, current.library_dir)
    catalog = LibraryCatalog(database, current)
    playlists = PlaylistStore(repository)
    management = Management(current, repository)
    access = SiteAccess(database)
    server_settings = ServerSettings(database, current)
    transcoding = Transcoding(repository)
    providers = Providers(repository)
    remote_storage = RemoteStorage(database, current, providers)
    catalog.remote_storage = management.remote_storage = transcoding.remote_storage = remote_storage
    diagnostics = Diagnostics(current.data_dir)
    diagnostics.database = database
    diagnostics.repository = repository
    platform = AgentPlatform(repository, auth)
    platform.settings = current
    platform.diagnostics = diagnostics
    platform.providers = providers
    platform.management = management
    providers.diagnostics = diagnostics
    management.diagnostics = diagnostics
    providers.platform = platform
    management.platform = platform
    podcasts = PodcastManager(
        database,
        providers=providers,
        storage_dir=current.podcasts_dir,
        allow_fake_ip=current.podcast_allow_fake_ip,
    )
    podcast_search = PodcastSearch(podcasts, regions=current.podcast_search_regions)
    podcast_identity_backfill = IdentityBackfill(podcasts, podcast_search)
    mcp = HTTPMCP(platform)
    mcp_oauth = MCPOAuth(database, auth, platform, server_settings)
    cast_hub = CastHub(database, auth, repository, podcast_manager=podcasts)
    auth.on_sessions_changed = cast_hub.events.sessions_changed
    from wildstring import compute
    from wildstring.podcast_transcription import PodcastTranscriptionService

    podcast_transcription = PodcastTranscriptionService(
        database,
        podcasts,
        events=cast_hub.events,
    )

    @asynccontextmanager
    async def lifespan(app: FastAPI):
        current.data_dir.mkdir(parents=True, exist_ok=True)
        _configure_temp_dir(current.data_dir)
        current.podcasts_dir.mkdir(parents=True, exist_ok=True)
        database.initialize()
        policy = server_settings.read()["connection_policy"]
        if policy != "legacy":
            with database.connect(write=True) as connection:
                connection.execute("DELETE FROM sessions WHERE transport=''")
                if policy == "https_only":
                    connection.execute("DELETE FROM sessions WHERE transport='http'")
        catalog.initialize()
        diagnostics.start()
        install_logging(diagnostics)
        playlists.ensure_default()
        if (
            current.admin_password is not None
            and current.admin_password.get_secret_value()
            and not auth.configured()
        ):
            auth.set_password(current.admin_password.get_secret_value(), only_if_empty=True)
        management.start()
        transcoding.start()
        providers.start()
        platform.start()
        podcasts.start()
        if current.podcast_identity_auto_backfill and podcasts.identity_backfill is not None:
            podcasts.identity_backfill.schedule_auto(
                current.podcast_identity_auto_backfill_delay_seconds
            )
        try:
            async with mcp.run():
                yield
        finally:
            await cast_hub.shutdown()
            await asyncio.to_thread(podcasts.stop)
            await asyncio.to_thread(platform.stop)
            await asyncio.to_thread(providers.stop)
            await asyncio.to_thread(management.stop)
            await asyncio.to_thread(transcoding.stop)
            await asyncio.to_thread(diagnostics.stop)
            database.close()

    development = current.environment != "production"
    app = FastAPI(
        title="WildString API",
        version=get_app_version(),
        lifespan=lifespan,
        docs_url="/docs" if development else None,
        redoc_url=None,
        openapi_url="/openapi.json" if development else None,
    )

    @app.get("/health")
    def health() -> dict[str, str]:
        return {"status": "ok", "version": app.version}

    @app.get("/health/ready")
    def ready() -> JSONResponse:
        checks: dict[str, str] = {}
        try:
            with TemporaryFile(dir=current.data_dir) as probe:
                probe.write(b"wildstring-readiness")
                probe.flush()
            checks["data_directory"] = "ok"
        except OSError:
            logger.warning("Data directory is not writable")
            checks["data_directory"] = "unavailable"
        try:
            with database.connect(scoped=False) as connection:
                enabled_roots = [
                    row[0]
                    for row in connection.execute("SELECT root FROM libraries WHERE enabled=1")
                ]
            if not enabled_roots:
                checks["music_directory"] = "ok"
            else:
                target_root = (
                    repository.root if str(repository.root) in enabled_roots else enabled_roots[0]
                )
                with os.scandir(target_root) as entries:
                    next(entries, None)
                checks["music_directory"] = "ok"
        except (OSError, sqlite3.Error):
            logger.warning("Music directory is not readable")
            checks["music_directory"] = "unavailable"
        try:
            checks["database"] = "ok" if database.check_ready() else "unavailable"
        except (sqlite3.Error, OSError):
            checks["database"] = "unavailable"
        available = all(result == "ok" for result in checks.values())
        return JSONResponse(
            {"status": "ok" if available else "unavailable", "checks": checks},
            status_code=200 if available else 503,
        )

    app.include_router(auth.router())
    app.include_router(auth.users_router())
    app.include_router(access.router(auth))
    app.include_router(server_settings.router(auth))
    app.state.remote_storage = remote_storage
    app.include_router(remote_storage.router(auth))
    app.state.transcoding = transcoding
    app.state.library_catalog = catalog
    app.state.podcasts = podcasts
    app.state.management = management
    app.include_router(catalog.router(auth))
    app.include_router(
        books_router(
            catalog,
            auth,
            transcoding,
            podcasts=podcasts,
            events=cast_hub.events,
            search_gate=podcast_search.gate,
            allow_fake_ip=current.podcast_allow_fake_ip,
        )
    )
    app.state.providers = providers
    app.state.diagnostics = diagnostics
    app.state.agent_platform = platform
    app.include_router(platform.router())
    app.include_router(mcp_oauth.router())
    app.router.routes.append(Route("/mcp", endpoint=mcp, methods=["GET", "POST", "DELETE"]))
    app.include_router(providers.router(auth))
    app.include_router(providers.sources.router(auth))
    app.include_router(providers.sources.scans.router(auth))
    app.include_router(providers.loudness.router(auth))
    app.include_router(library_router(repository, auth, transcoding))
    app.include_router(transcoding.router(auth))
    app.include_router(listening_router(repository, auth, providers))
    app.include_router(playlist_router(playlists, auth))
    app.include_router(management_router(management, auth))
    app.include_router(
        experience_router(repository, auth, providers, platform, events=cast_hub.events)
    )
    app.include_router(podcasts.resources.router(auth))
    app.include_router(podcast_transcription.router(auth))
    app.include_router(compute.router(podcast_transcription, auth))
    app.include_router(artwork_router(podcasts, auth))
    app.include_router(
        podcast_router(
            podcasts,
            auth,
            search=podcast_search,
            events=cast_hub.events,
            identity_backfill=podcast_identity_backfill,
        )
    )
    app.include_router(catalog_gaps_router(database, auth))

    app.include_router(diagnostics_router(diagnostics, auth, database))
    app.include_router(retention_router(database, auth))
    app.state.cast_hub = cast_hub
    app.include_router(cast_hub.router())

    @app.get("/oauth/authorize", include_in_schema=False)
    def oauth_authorize_page():
        headers = {"Cache-Control": "no-store", "Referrer-Policy": "no-referrer"}
        if current.web_dir is not None:
            return FileResponse(current.web_dir / "index.html", headers=headers)
        return JSONResponse({"detail": "web_ui_unavailable"}, status_code=503, headers=headers)

    if current.web_dir is not None:
        web_index = current.web_dir / "index.html"

        @app.get("/books/{book_id}/read", include_in_schema=False)
        def book_reader(book_id: str):
            return FileResponse(web_index)

        app.mount("/", StaticFiles(directory=current.web_dir, html=True), name="web")

    app.add_middleware(LibraryAccess, auth=auth, catalog=catalog, router=app.router)
    app.add_middleware(ConnectionSecurity, server_settings=server_settings)
    app.add_middleware(HostAllowlist, access=access)
    app.add_middleware(CallbackPrivacy)
    app.add_middleware(RequestTrace, diagnostics=diagnostics)
    if os.environ.get("WILDSTRING_SERVER_TIMING") == "1":
        app.add_middleware(ServerTiming)

    app.add_middleware(ProxyHeadersMiddleware, trusted_hosts=current.trusted_proxies)

    return app
