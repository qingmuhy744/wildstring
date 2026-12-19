use serde::{Deserialize, Serialize};
use tokio::sync::broadcast;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ServerEvent {
    pub event: String,
    pub data: serde_json::Value,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub user_id: Option<String>,
}

#[derive(Clone)]
pub struct EventBus {
    tx: broadcast::Sender<ServerEvent>,
}

impl Default for EventBus {
    fn default() -> Self {
        Self::new(512)
    }
}

impl EventBus {
    pub fn new(capacity: usize) -> Self {
        let (tx, _) = broadcast::channel(capacity);
        Self { tx }
    }

    pub fn publish(&self, event: impl Into<String>, data: serde_json::Value) {
        let _ = self.tx.send(ServerEvent {
            event: event.into(),
            data,
            user_id: None,
        });
    }

    pub fn publish_for_user(
        &self,
        user_id: impl Into<String>,
        event: impl Into<String>,
        data: serde_json::Value,
    ) {
        let _ = self.tx.send(ServerEvent {
            event: event.into(),
            data,
            user_id: Some(user_id.into()),
        });
    }

    pub fn sessions_changed(&self, user_id: impl Into<String>) {
        self.publish_for_user(
            user_id,
            "sessions.changed",
            serde_json::json!({ "ok": true }),
        );
    }

    pub fn subscribe(&self) -> broadcast::Receiver<ServerEvent> {
        self.tx.subscribe()
    }
}
