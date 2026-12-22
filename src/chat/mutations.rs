use std::{
    collections::{BTreeMap, BTreeSet},
    fs,
};

use anyhow::{Context, Result, ensure};
use serde::{Deserialize, Serialize};

use super::*;

pub(super) const DELETED_TEXT: &str = "Message deleted";
const REACTIONS: &[&str] = &["👍", "❤️", "😂", "😮", "😢", "🙏"];

#[derive(Clone, Copy, Debug, Default, Deserialize, Serialize)]
pub(super) struct ContentVersion {
    revision: u64,
    pub(super) deleted: bool,
}

impl ContentVersion {
    pub(super) fn is_original(&self) -> bool {
        self.revision == 0
    }

    pub(super) fn validate(
        &self,
        text: &str,
        attachment: &Option<Attachment>,
        reply: &Option<MessageRef>,
    ) -> Result<()> {
        if self.deleted {
            ensure!(
                !self.is_original()
                    && text == DELETED_TEXT
                    && attachment.is_none()
                    && reply.is_none(),
                "invalid deleted message"
            );
        } else if !self.is_original() {
            ensure!(attachment.is_none(), "only text messages can be edited");
        }
        Ok(())
    }
}

#[derive(Clone, Default, Deserialize, Serialize)]
pub struct MessageMarks {
    pub(super) content: ContentVersion,
    #[serde(default)]
    reactions: BTreeMap<EndpointId, Reaction>,
    #[serde(default, skip_serializing_if = "BTreeSet::is_empty")]
    pub(super) read_by: BTreeSet<EndpointId>,
}

#[derive(Clone, Deserialize, Serialize)]
struct Reaction {
    revision: u64,
    emoji: Option<String>,
}

impl MessageMarks {
    // Merge each author's latest reaction independently. Tombstones win
    // against stale offline edits and must never turn back into live messages.
    pub(super) fn sync_from(&mut self, other: &Self) -> (bool, bool) {
        if self.content.deleted { return (false, false); }
        if other.content.deleted {
            *self = other.clone();
            return (true, true);
        }
        let replace = other.content.revision > self.content.revision;
        if replace { self.content = other.content; }
        let mut changed = replace;
        for (peer,reaction) in &other.reactions {
            if self.reactions.get(peer).is_none_or(|r| r.revision < reaction.revision) {
                self.reactions.insert(*peer, reaction.clone());
                changed = true;
            }
        }
        let before = self.read_by.len();
        self.read_by.extend(&other.read_by);
        (changed || before != self.read_by.len(), replace)
    }

    pub(super) fn is_empty(&self) -> bool {
        self.content.is_original() && self.reactions.is_empty() && self.read_by.is_empty()
    }

    pub(super) fn from_content(content: ContentVersion) -> Self {
        Self {
            content,
            ..Self::default()
        }
    }
}

#[derive(Clone, Deserialize, Serialize)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum Mutation {
    Edit { text: String },
    Delete,
    React { emoji: Option<String> },
}

impl Mutation {
    fn is_reaction(&self) -> bool {
        matches!(self, Self::React { .. })
    }

    fn validate(&self) -> Result<()> {
        match self {
            Self::Edit { text } => validate_text(text),
            Self::React { emoji: Some(emoji) } => {
                ensure!(
                    REACTIONS.contains(&emoji.as_str()),
                    "choose a supported reaction"
                );
                Ok(())
            }
            _ => Ok(()),
        }
    }
}

#[derive(Clone, Deserialize, Serialize)]
pub(super) struct Update {
    message: MessageRef,
    version: u64,
    change: Mutation,
}

#[derive(Clone, Eq, PartialEq, Deserialize, Serialize)]
enum Room {
    Direct(EndpointId),
    Group(String),
}

impl Room {
    fn parse(target: &str) -> Result<Self> {
        Ok(if is_hex_id(target) {
            Self::Group(target.to_owned())
        } else {
            Self::Direct(target.parse()?)
        })
    }
}

#[derive(Clone, Deserialize, Serialize)]
pub(super) struct PendingMutation {
    pub(super) id: String,
    room: Room,
    update: Update,
    pub(super) recipients: BTreeSet<EndpointId>,
}

struct MessageParts<'a> {
    text: &'a mut String,
    attachment: &'a mut Option<Attachment>,
    reply_to: &'a mut Option<MessageRef>,
    marks: &'a mut MessageMarks,
}

impl MessageParts<'_> {
    fn version(&self, actor: EndpointId, change: &Mutation) -> u64 {
        if change.is_reaction() {
            self.marks
                .reactions
                .get(&actor)
                .map_or(0, |reaction| reaction.revision)
        } else {
            self.marks.content.revision
        }
    }

    fn apply(&mut self, actor: EndpointId, update: &Update) -> Result<(bool, bool)> {
        ensure!(update.version > 0, "invalid message update version");
        if !update.change.is_reaction() {
            ensure!(
                actor == update.message.author,
                "only the author can edit or delete a message"
            );
        }
        update.change.validate()?;
        if self.marks.content.deleted || update.version <= self.version(actor, &update.change) {
            return Ok((false, false));
        }
        match &update.change {
            Mutation::Edit { text } => {
                ensure!(
                    self.attachment.is_none(),
                    "only text messages can be edited"
                );
                *self.text = text.clone();
                self.marks.content.revision = update.version;
            }
            Mutation::Delete => {
                let erase_file = self.attachment.take().is_some();
                self.reply_to.take();
                *self.text = DELETED_TEXT.to_owned();
                self.marks.content = ContentVersion {
                    revision: update.version,
                    deleted: true,
                };
                self.marks.reactions.clear();
                self.marks.read_by.clear();
                return Ok((true, erase_file));
            }
            Mutation::React { emoji } => {
                self.marks.reactions.insert(
                    actor,
                    Reaction {
                        revision: update.version,
                        emoji: emoji.clone(),
                    },
                );
            }
        }
        Ok((true, false))
    }
}

impl History {
    fn mutation_parts(
        &mut self,
        room: &Room,
        local: EndpointId,
        target: &MessageRef,
    ) -> Option<(MessageParts<'_>, BTreeSet<EndpointId>)> {
        match room {
            Room::Direct(peer) if *peer == local => {
                let message = self.self_messages.iter_mut().find(|message| {
                    message.id == target.id && target.author == local
                })?;
                Some((
                    MessageParts {
                        text: &mut message.text,
                        attachment: &mut message.attachment,
                        reply_to: &mut message.reply_to,
                        marks: &mut message.marks,
                    },
                    BTreeSet::new(),
                ))
            }
            Room::Direct(peer) => {
                let contact = self.contacts.get_mut(peer)?;
                let message = contact.messages.iter_mut().find(|message| {
                    message.id == target.id
                        && target.author == if message.outgoing { local } else { *peer }
                })?;
                Some((
                    MessageParts {
                        text: &mut message.text,
                        attachment: &mut message.attachment,
                        reply_to: &mut message.reply_to,
                        marks: &mut message.marks,
                    },
                    BTreeSet::from([*peer]),
                ))
            }
            Room::Group(id) => {
                let group = self.groups.get_mut(id)?;
                if group.removed || !group.roster.members.contains_key(&local) {
                    return None;
                }
                let message = group
                    .messages
                    .iter_mut()
                    .find(|message| message.id == target.id && message.author == target.author)?;
                let mut audience = message.audience.clone().unwrap_or_default();
                audience.insert(message.author);
                audience.retain(|peer| *peer != local && group.roster.members.contains_key(peer));
                Some((
                    MessageParts {
                        text: &mut message.text,
                        attachment: &mut message.attachment,
                        reply_to: &mut message.reply_to,
                        marks: &mut message.marks,
                    },
                    audience,
                ))
            }
        }
    }

    pub(super) fn pending_mutation(
        &self,
        peer: EndpointId,
        skipped: &HashSet<String>,
    ) -> Option<Delivery> {
        self.mutations.iter().find_map(|pending| {
            if skipped.contains(&pending.id) || !pending.recipients.contains(&peer) {
                return None;
            }
            let (address, group, revision) = match &pending.room {
                Room::Direct(target) if *target == peer => {
                    (self.contacts.get(&peer)?.address.clone(), None, 0)
                }
                Room::Direct(_) => return None,
                Room::Group(id) => {
                    let group = self.groups.get(id)?;
                    if group.removed {
                        return None;
                    }
                    let member = group.roster.members.get(&peer)?;
                    let address = self
                        .contacts
                        .get(&peer)
                        .map_or(&member.address, |contact| &contact.address);
                    (address.clone(), Some(id.clone()), group.roster.revision)
                }
            };
            Some(Delivery {
                address,
                request: Request::MessageUpdate {
                    group,
                    revision,
                    update: pending.update.clone(),
                },
                key: DeliveryKey::Mutation(pending.id.clone()),
            })
        })
    }
}

impl Chat {
    pub(super) fn mutate_message(
        &self,
        target: &str,
        message: MessageRef,
        change: Mutation,
    ) -> Result<()> {
        let room = Room::parse(target)?;
        let local = self.inner.local_id();
        let mut store = self.inner.store.lock().unwrap();
        let mut next = store.history.clone();
        let (mut parts, recipients) = next
            .mutation_parts(&room, local, &message)
            .context("message not found")?;
        ensure!(!parts.marks.content.deleted, "message was deleted");
        let version = parts
            .version(local, &change)
            .checked_add(1)
            .context("message update limit reached")?;
        let update = Update {
            message,
            version,
            change,
        };
        let (_, erase_file) = parts.apply(local, &update)?;
        next.mutations.retain(|pending| {
            pending.room != room
                || pending.update.message != update.message
                || (pending.update.change.is_reaction() != update.change.is_reaction()
                    && !matches!(&update.change, Mutation::Delete))
        });
        // After committing the tombstone, attachment access is denied even if unlink fails.
        let path = erase_file.then(|| self.inner.mutation_file(&room, &update.message));
        if !recipients.is_empty() {
            next.mutations.push(PendingMutation {
                id: random_hex::<16>()?,
                room,
                update,
                recipients,
            });
        }
        store.save(next)?;
        if let Some(path) = path {
            let _ = fs::remove_file(path);
        }
        self.inner.queued.notify_one();
        Ok(())
    }
}

impl Inner {
    pub(super) fn accept_update(
        &self,
        store: &mut Store,
        peer: EndpointId,
        group: Option<&str>,
        revision: u64,
        update: Update,
    ) -> Result<Receipt> {
        let local = self.local_id();
        let room = if let Some(id) = group {
            let Some(group) = store.history.groups.get(id) else {
                return Ok(Receipt::Unavailable);
            };
            if group.removed
                || group.roster.revision != revision
                || !group.roster.members.contains_key(&peer)
            {
                return Ok(Receipt::Unavailable);
            }
            Room::Group(id.to_owned())
        } else {
            Room::Direct(peer)
        };
        let mut next = store.history.clone();
        let Some((mut message, audience)) = next.mutation_parts(&room, local, &update.message)
        else {
            return Ok(Receipt::Unavailable);
        };
        ensure!(
            audience.contains(&peer),
            "sender was outside the message audience"
        );
        let (changed, erase_file) = message.apply(peer, &update)?;
        if changed {
            store.save(next)?;
        }
        if erase_file {
            let _ = fs::remove_file(self.mutation_file(&room, &update.message));
        }
        Ok(Receipt::Saved)
    }

    fn mutation_file(&self, room: &Room, reference: &MessageRef) -> PathBuf {
        let outgoing = reference.author == self.local_id();
        match room {
            Room::Direct(peer) => self.file_path(*peer, &reference.id, outgoing),
            Room::Group(id) => self.group_file_path(id, reference.author, &reference.id, outgoing),
        }
    }
}
