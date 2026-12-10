use std::collections::{HashSet, VecDeque};

#[derive(Debug, Clone)]
pub struct CommandDeduplicator {
    capacity: usize,
    order: VecDeque<u64>,
    seen: HashSet<u64>,
    last_command_id: Option<u64>,
}

impl CommandDeduplicator {
    pub fn new(capacity: usize) -> Self {
        Self {
            capacity: capacity.max(1),
            order: VecDeque::with_capacity(capacity.max(1)),
            seen: HashSet::with_capacity(capacity.max(1)),
            last_command_id: None,
        }
    }

    /// Returns `true` if `command_id` has not been seen inside the tracked window.
    pub fn check_and_record(&mut self, command_id: u64) -> bool {
        if self.seen.contains(&command_id) {
            return false;
        }
        if self.order.len() == self.capacity {
            if let Some(evicted) = self.order.pop_front() {
                self.seen.remove(&evicted);
            }
        }
        self.order.push_back(command_id);
        self.seen.insert(command_id);
        self.last_command_id = Some(
            self.last_command_id
                .map_or(command_id, |prev| prev.max(command_id)),
        );
        true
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
