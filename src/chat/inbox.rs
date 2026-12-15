use super::{Chat, EndpointId, History, is_hex_id};
use anyhow::{Context, Result};
use serde::{Deserialize, Serialize};

#[derive(Clone, Copy, Default, Deserialize, Serialize)]
pub(super) struct InboxState {
    read_through: usize,
    pub unread: usize,
    pub muted: bool,
}

impl History {
    pub(super) fn inbox_state(&self, target: &str) -> InboxState {
        self.inbox.get(target).copied().unwrap_or_default()
    }

    pub(super) fn record_incoming(&mut self, target: &str, position: usize) -> bool {
        let state = self.inbox.entry(target.to_owned()).or_insert(InboxState {
            read_through: position,
            ..InboxState::default()
        });
        state.unread += 1;
        !state.muted
    }

    fn inbox_message_count(&self, target: &str, local: EndpointId) -> Result<usize> {
        if is_hex_id(target) {
            return Ok(self
                .groups
                .get(target)
                .context("group not found")?
                .message_count());
        }
        let peer = target.parse::<EndpointId>()?;
        if peer == local {
            return Ok(self.self_messages.len());
        }
        Ok(self
            .contacts
            .get(&peer)
            .context("contact not found")?
            .messages
            .len())
    }

    fn incoming_between(
        &self,
        target: &str,
        local: EndpointId,
        start: usize,
        end: usize,
    ) -> Result<usize> {
        if is_hex_id(target) {
            return Ok(self
                .groups
                .get(target)
                .context("group not found")?
                .incoming_between(local, start, end));
        }
        let messages = &self
            .contacts
            .get(&target.parse::<EndpointId>()?)
            .context("contact not found")?
            .messages;
        Ok(messages[start..end]
            .iter()
            .filter(|message| !message.outgoing)
            .count())
    }
}

impl Chat {
    fn inbox_target(target: &str) -> Result<String> {
        if is_hex_id(target) {
            return Ok(target.to_owned());
        }
        Ok(target.parse::<EndpointId>()?.to_string())
    }

    pub(super) fn mark_read(&self, target: &str, through: usize) -> Result<()> {
        let target = Self::inbox_target(target)?;
        let local = self.inner.endpoint.id();
        let mut store = self.inner.store.lock().unwrap();
        let count = store.history.inbox_message_count(&target, local)?;
        let state = store.history.inbox_state(&target);
        let through = through.min(count);
        if state.unread == 0 || through <= state.read_through {
            return Ok(());
        }
        let unread = if through == count {
            0
        } else {
            state.unread.saturating_sub(store.history.incoming_between(
                &target,
                local,
                state.read_through,
                through,
            )?)
        };
        let mut next = store.history.clone();
        next.queue_reads(&target, local, state.read_through, through);
        next.inbox.insert(
            target,
            InboxState {
                read_through: through,
                unread,
                ..state
            },
        );
        store.save(next)?;
        self.inner.queued.notify_one();
        Ok(())
    }

    pub(super) fn set_muted(&self, target: &str, muted: bool) -> Result<()> {
        let target = Self::inbox_target(target)?;
        let local = self.inner.endpoint.id();
        let mut store = self.inner.store.lock().unwrap();
        if target.parse::<EndpointId>().ok() == Some(local) {
            if store.history.self_muted == muted {
                return Ok(());
            }
            let mut next = store.history.clone();
            next.self_muted = muted;
            return store.save(next);
        }
        let count = store.history.inbox_message_count(&target, local)?;
        let state = store
            .history
            .inbox
            .get(&target)
            .copied()
            .unwrap_or(InboxState {
                read_through: count,
                ..InboxState::default()
            });
        if state.muted == muted {
            return Ok(());
        }
        let mut next = store.history.clone();
        next.inbox.insert(target, InboxState { muted, ..state });
        store.save(next)
    }
}
