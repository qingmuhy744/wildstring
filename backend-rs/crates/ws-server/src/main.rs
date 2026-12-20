use std::path::PathBuf;

use clap::{Parser, Subcommand};
use ws_core::{AppState, Config, Db};

#[derive(Parser)]
#[command(name = "wildstring-rs", version)]
struct Cli {
    #[command(subcommand)]
    command: Option<Commands>,
}

#[derive(Subcommand)]
enum Commands {
    Serve,
    Healthcheck {
        #[arg(long)]
        url: String,
    },
    BenchDb,
    ImportMusic {
        library_id: String,
        source_dir: PathBuf,
    },
}

#[tokio::main]
async fn main() -> anyhow::Result<()> {
    tracing_subscriber::fmt()
        .with_env_filter(
            tracing_subscriber::EnvFilter::try_from_default_env()
                .unwrap_or_else(|_| tracing_subscriber::EnvFilter::new("info")),
        )
        .init();

    let cli = Cli::parse();
    match cli.command.unwrap_or(Commands::Serve) {
        Commands::Healthcheck { url } => {
            let resp = reqwest::Client::builder()
                .timeout(std::time::Duration::from_secs(5))
                .build()?
                .get(&url)
                .send()
                .await?;
            if !resp.status().is_success() {
                anyhow::bail!("healthcheck failed: HTTP {}", resp.status());
            }
            Ok(())
        }
        Commands::BenchDb => {
            let cfg = Config::from_env();
            let res = ws_core::db::bench_db(cfg.db_path())?;
            println!("{}", serde_json::to_string(&res)?);
            Ok(())
        }
        Commands::ImportMusic {
            library_id,
            source_dir,
        } => {
            let cfg = Config::from_env();
            cfg.ensure_dirs()?;
            cfg.apply_process_tmpdir();
            let db = Db::open(cfg.db_path())?;
            let state = AppState::new(cfg, db);
            let res = ws_music::import_directory(&state, &library_id, &source_dir)
                .map_err(|e| anyhow::anyhow!("{e}"))?;
            println!("{}", serde_json::to_string_pretty(&res)?);
            Ok(())
        }
        Commands::Serve => {
            let cfg = Config::from_env();
            cfg.ensure_dirs()?;
            cfg.apply_process_tmpdir();
            let db = Db::open(cfg.db_path())?;
            if let Some(ref pw) = cfg.admin_password {
                ws_core::auth::bootstrap_admin(&db, pw)?;
            }
            let state = AppState::new(cfg.clone(), db);
            ws_music::spawn_background(state.clone());
            ws_podcasts::spawn_background(state.clone());
            ws_books::spawn_background(state.clone());
            ws_providers::spawn_background(state.clone());
            ws_agent::spawn_background(state.clone());
            let app = ws_server::build_app(state.clone());
            let addr = format!("{}:{}", cfg.host, cfg.port);
            let listener = tokio::net::TcpListener::bind(&addr).await?;
            tracing::info!(%addr, version = ws_core::APP_VERSION, "wildstring-rs listening");
            axum::serve(listener, app)
                .with_graceful_shutdown(shutdown_signal(state.clone()))
                .await?;
            state.db.checkpoint_truncate();
            tracing::info!("wildstring-rs shut down cleanly");
            Ok(())
        }
    }
}

async fn shutdown_signal(state: AppState) {
    let ctrl_c = async {
        let _ = tokio::signal::ctrl_c().await;
    };
    #[cfg(unix)]
    let terminate = async {
        if let Ok(mut sig) =
            tokio::signal::unix::signal(tokio::signal::unix::SignalKind::terminate())
        {
            sig.recv().await;
        }
    };
    #[cfg(not(unix))]
    let terminate = std::future::pending::<()>();
    tokio::select! {
        _ = ctrl_c => {},
        _ = terminate => {},
    }
    let _ = state.shutdown.send(true);
}
