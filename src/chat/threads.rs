use super::{Attachment, EndpointId, Message, is_hex_id};
use anyhow::{Result, ensure};
use serde::{Deserialize, Serialize};
use std::collections::{BTreeMap, HashSet};

#[derive(Clone, Debug, Deserialize, Eq, PartialEq, Serialize)]
pub struct MessageRef {
    pub author: EndpointId,
    pub id: String,
}

#[derive(Debug, Serialize)]
pub struct MessageExcerpt {
    pub target: MessageRef,
    pub position: usize,
    pub time: u64,
    pub text: String,
}

pub(super) struct MessageEntry<'a> {
    pub author: EndpointId,
    pub id: &'a str,
    pub time: u64,
    pub text: &'a str,
    pub attachment: Option<&'a Attachment>,
    pub deleted: bool,
}

impl Message {
    pub(super) fn entry(&self, local: EndpointId, peer: EndpointId) -> MessageEntry<'_> {
        MessageEntry {
            author: if self.outgoing { local } else { peer },
            id: &self.id,
            time: self.time,
            text: &self.text,
            attachment: self.attachment.as_ref(),
            deleted: self.marks.content.deleted,
        }
    }
}

impl MessageEntry<'_> {
    pub(super) fn matches(&self, target: &MessageRef) -> bool {
        self.author == target.author && self.id == target.id
    }

    fn display_text(&self) -> &str {
        match self.attachment {
            Some(file) if file.voice.is_some() => "Voice note",
            Some(file) => &file.name,
            None => self.text,
        }
    }

    fn excerpt(&self, position: usize, text: String) -> MessageExcerpt {
        MessageExcerpt {
            target: MessageRef {
                author: self.author,
                id: self.id.to_owned(),
            },
            position,
            time: self.time,
            text,
        }
    }
}

pub(super) fn validate_reply(
    target: &Option<MessageRef>,
    author: EndpointId,
    id: &str,
) -> Result<()> {
    if let Some(target) = target {
        ensure!(is_hex_id(&target.id), "invalid original message ID");
        ensure!(
            target.author != author || target.id != id,
            "a message cannot reply to itself"
        );
    }
    Ok(())
}

pub(super) fn excerpts<'a>(
    targets: impl Iterator<Item = &'a MessageRef>,
    entries: impl DoubleEndedIterator<Item = MessageEntry<'a>> + ExactSizeIterator,
) -> BTreeMap<String, MessageExcerpt> {
    let mut needed: HashSet<_> = targets
        .map(|target| (target.author, target.id.as_str()))
        .collect();
    let mut found = BTreeMap::new();
    if needed.is_empty() {
        return found;
    }
    for (position, entry) in entries.enumerate().rev() {
        if needed.remove(&(entry.author, entry.id)) {
            let text = entry.display_text().chars().take(180).collect();
            found.insert(
                format!("{}:{}", entry.author, entry.id),
                entry.excerpt(position, text),
            );
        }
        if needed.is_empty() {
            break;
        }
    }
    found
}

pub(super) fn search<'a>(
    query: &str,
    entries: impl DoubleEndedIterator<Item = MessageEntry<'a>> + ExactSizeIterator,
) -> Vec<MessageExcerpt> {
    let query = query.to_lowercase();
    entries
        .enumerate()
        .rev()
        .filter(|(_, entry)| !entry.deleted)
        .filter_map(|(position, entry)| {
            let text = entry.display_text();
            text.to_lowercase()
                .contains(&query)
                .then(|| entry.excerpt(position, text.to_owned()))
        })
        .take(30)
        .collect()
}
