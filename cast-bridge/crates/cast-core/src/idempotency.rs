use std::collections::{HashMap, VecDeque};

#[derive(Debug, Clone)]
pub struct CommandDeduplicator {
    capacity: usize,
    order: VecDeque<u64>,
    results: HashMap<u64, Result<(), String>>,
    last_command_id: Option<u64>,
}

impl CommandDeduplicator {
    pub fn new(capacity: usize) -> Self {
        Self {
            capacity: capacity.max(1),
            order: VecDeque::with_capacity(capacity.max(1)),
            results: HashMap::with_capacity(capacity.max(1)),
            last_command_id: None,
        }
    }

    pub fn get(&self, command_id: u64) -> Option<&Result<(), String>> {
        self.results.get(&command_id)
    }

    pub fn record(&mut self, command_id: u64, result: Result<(), String>) {
        if self.results.contains_key(&command_id) {
            return;
        }
        if self.order.len() == self.capacity {
            if let Some(evicted) = self.order.pop_front() {
                self.results.remove(&evicted);
            }
        }
        self.order.push_back(command_id);
        self.results.insert(command_id, result);
        self.last_command_id = Some(
            self.last_command_id
                .map_or(command_id, |prev| prev.max(command_id)),
        );
    }

    pub fn last_command_id(&self) -> Option<u64> {
        self.last_command_id
    }

    pub fn len(&self) -> usize {
        self.order.len()
    }

    pub fn is_empty(&self) -> bool {
        self.order.is_empty()
    }
}
