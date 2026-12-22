use super::*;
use std::collections::BTreeSet;

pub(super) const GROUP_LIMIT: usize = 64;
const MEMBER_LIMIT: usize = 24;

#[derive(Clone, Debug, Deserialize, PartialEq, Eq, Serialize)]
pub(super) struct GroupRoster {
    pub(super) id: String,
    pub(super) label: String,
    pub(super) owner: EndpointId,
    pub(super) members: BTreeMap<EndpointId, Member>,
    #[serde(default)]
    pub(super) revision: u64,
    #[serde(default)]
    admins: BTreeSet<EndpointId>,
}

#[derive(Clone, Debug, Deserialize, PartialEq, Eq, Serialize)]
pub(super) struct Member {
    label: String,
    pub(super) address: EndpointAddr,
}

#[derive(Clone, Deserialize, Serialize)]
pub(super) struct Group {
    pub(super) roster: GroupRoster,
    pub(super) invitations: BTreeSet<EndpointId>,
    pub(super) messages: Vec<GroupMessage>,
    #[serde(default)]
    pub(super) removals: BTreeMap<EndpointId, Removal>,
    #[serde(default)]
    pub(super) removed: bool,
}

#[derive(Clone, Deserialize, Serialize)]
pub(super) struct RemovalMarker {
    owner: EndpointId,
    revision: u64,
}

#[derive(Clone, Deserialize, Serialize)]
pub(super) struct Removal {
    address: EndpointAddr,
    revision: u64,
}

#[derive(Deserialize, Serialize)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum GroupChange {
    Rename { label: String },
    Add { member: EndpointId },
    Remove { member: EndpointId },
    SetAdmin { member: EndpointId, enabled: bool },
    Leave,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum GroupRole {
    Owner,
    Admin,
    Member,
    FormerMember,
}

#[derive(Serialize)]
pub struct GroupDetails {
    pub label: String,
    pub revision: u64,
    pub role: GroupRole,
    pub members: Vec<GroupPerson>,
    pub add_candidates: Vec<GroupPerson>,
}

#[derive(Serialize)]
pub struct GroupPerson {
    pub id: EndpointId,
    pub label: String,
    pub role: GroupRole,
    pub is_self: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub avatar: Option<String>,
}

#[derive(Clone, Deserialize, Serialize)]
pub(super) struct GroupMessage {
    pub(super) id: String,
    pub(super) author: EndpointId,
    pub(super) time: u64,
    pub(super) text: String,
    pub(super) attachment: Option<Attachment>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub(super) reply_to: Option<MessageRef>,
    #[serde(default, skip_serializing_if = "MessageMarks::is_empty")]
    pub(super) marks: MessageMarks,
    pub(super) pending: BTreeSet<EndpointId>,
    #[serde(default)]
    pub(super) audience: Option<BTreeSet<EndpointId>>,
}

impl GroupMessage {
    fn entry(&self) -> MessageEntry<'_> {
        MessageEntry {
            author: self.author,
            id: &self.id,
            time: self.time,
            text: &self.text,
            attachment: self.attachment.as_ref(),
            deleted: self.marks.content.deleted,
        }
    }
}

#[derive(Serialize)]
pub(super) struct GroupSummary {
    id: String,
    label: String,
    members: usize,
    last: Option<GroupPreview>,
    unread: usize,
    muted: bool,
}

#[derive(Serialize)]
struct GroupPreview {
    time: u64,
    text: String,
}

#[derive(Serialize)]
pub struct GroupConversation {
    pub total: usize,
    pub end: usize,
    pub messages: Vec<GroupMessageView>,
    pub active: bool,
    pub typing: Vec<String>,
    pub quotes: BTreeMap<String, MessageExcerpt>,
}

#[derive(Serialize)]
pub struct GroupMessageView {
    pub id: String,
    pub author: EndpointId,
    pub author_label: String,
    pub text: String,
    pub time: u64,
    pub outgoing: bool,
    pub delivered_count: usize,
    pub recipient_count: usize,
    pub attachment: Option<Attachment>,
    pub reply_to: Option<MessageRef>,
    pub marks: MessageMarks,
}

impl History {
    pub(super) fn call_members(
        &self,
        id: &str,
        local: EndpointId,
    ) -> Result<(String, u64, Vec<EndpointId>)> {
        let group = self.groups.get(id).context("group not found")?;
        ensure!(
            !group.removed && group.roster.members.contains_key(&local),
            "you are no longer in this group"
        );
        Ok((
            group.roster.label.clone(),
            group.roster.revision,
            group.roster.members.keys().copied().collect(),
        ))
    }

    pub(super) fn call_group_peer(
        &self,
        id: &str,
        local: EndpointId,
        peer: EndpointId,
        revision: u64,
    ) -> Result<(EndpointAddr, String)> {
        let group = self.groups.get(id).context("group not found")?;
        ensure!(
            !group.removed
                && group.roster.members.contains_key(&local)
                && group.roster.revision == revision
                && (2..=6).contains(&group.roster.members.len()),
            "group changed or call is unavailable"
        );
        let member = group
            .roster
            .members
            .get(&peer)
            .context("caller is not in this group")?;
        let address = self
            .contacts
            .get(&peer)
            .map(|contact| &contact.address)
            .unwrap_or(&member.address);
        Ok((address.clone(), group.roster.label.clone()))
    }

    pub(super) fn group_summaries(&self) -> Vec<GroupSummary> {
        let mut groups: Vec<_> = self.groups.values().collect();
        groups.sort_by_key(|group| std::cmp::Reverse(group.messages.last().map(|msg| msg.time)));
        groups
            .into_iter()
            .map(|group| {
                let inbox = self.inbox_state(&group.roster.id);
                GroupSummary {
                    id: group.roster.id.clone(),
                    label: group.roster.label.clone(),
                    members: group.roster.members.len(),
                    last: group.messages.last().map(|message| GroupPreview {
                        time: message.time,
                        text: match &message.attachment {
                            Some(attachment) if attachment.voice.is_some() => "Voice note".into(),
                            Some(attachment) => attachment.name.clone(),
                            None => message.text.chars().take(160).collect(),
                        },
                    }),
                    unread: inbox.unread,
                    muted: inbox.muted,
                }
            })
            .collect()
    }

    pub(super) fn group_peers(&self) -> impl Iterator<Item = EndpointId> + '_ {
        self.groups.values().flat_map(|group| {
            group
                .roster
                .members
                .keys()
                .chain(group.removals.keys())
                .copied()
        })
    }

    pub(super) fn pending_group(&self, local: EndpointId, peer: EndpointId) -> Option<Delivery> {
        for (group_id, group) in &self.groups {
            if group.removed {
                continue;
            }
            if let Some(removal) = group.removals.get(&peer) {
                return Some(Delivery {
                    address: removal.address.clone(),
                    request: Request::GroupRemoved {
                        group: group_id.clone(),
                        revision: removal.revision,
                    },
                    key: DeliveryKey::GroupRoster {
                        group: group_id.clone(),
                        revision: removal.revision,
                        removal: true,
                    },
                });
            }
            let Some(member) = group.roster.members.get(&peer) else {
                continue;
            };
            let address = self
                .contacts
                .get(&peer)
                .map(|contact| &contact.address)
                .unwrap_or(&member.address);
            if group.invitations.contains(&peer) {
                return Some(Delivery {
                    address: address.clone(),
                    request: Request::GroupInvite {
                        roster: group.roster.clone(),
                    },
                    key: DeliveryKey::GroupRoster {
                        group: group_id.clone(),
                        revision: group.roster.revision,
                        removal: false,
                    },
                });
            }
            if let Some(message) = group
                .messages
                .iter()
                .find(|msg| msg.author == local && msg.pending.contains(&peer))
            {
                return Some(Delivery {
                    address: address.clone(),
                    request: Request::GroupText {
                        group: group_id.clone(),
                        revision: group.roster.revision,
                        id: message.id.clone(),
                        text: message.text.clone(),
                        attachment: message.attachment.clone(),
                        reply_to: message.reply_to.clone(),
                        content: message.marks.content,
                    },
                    key: DeliveryKey::GroupMessage {
                        group: group_id.clone(),
                        id: message.id.clone(),
                    },
                });
            }
        }
        None
    }

    pub(super) fn acknowledge_roster(
        &mut self,
        peer: EndpointId,
        group: &str,
        revision: u64,
        removal: bool,
    ) -> Result<()> {
        let group = self.groups.get_mut(group).context("group not found")?;
        if removal {
            if group
                .removals
                .get(&peer)
                .is_some_and(|notice| notice.revision == revision)
            {
                group.removals.remove(&peer);
            }
        } else if group.roster.revision == revision {
            group.invitations.remove(&peer);
        }
        Ok(())
    }

    pub(super) fn acknowledge_group_message(
        &mut self,
        local: EndpointId,
        peer: EndpointId,
        group: &str,
        id: &str,
    ) -> Result<()> {
        let group = self.groups.get_mut(group).context("group not found")?;
        let message = group
            .messages
            .iter_mut()
            .find(|msg| msg.author == local && msg.id == id)
            .context("group message not found")?;
        message.pending.remove(&peer);
        Ok(())
    }
}

impl Chat {
    pub fn create_group(&self, label: &str, peers: Vec<EndpointId>) -> Result<String> {
        let label = checked_label(label)?.context("enter a group name")?;
        let local = self.inner.local_id();
        let peers: BTreeSet<_> = peers.into_iter().collect();
        ensure!(
            (2..MEMBER_LIMIT).contains(&peers.len()) && !peers.contains(&local),
            "choose between 2 and 23 contacts"
        );
        let mut store = self.inner.store.lock().unwrap();
        ensure!(
            store.history.groups.len() < GROUP_LIMIT,
            "group list is full"
        );
        let mut members = BTreeMap::new();
        let self_name = if store.history.profile.name.is_empty() {
            format!("Device {}", &local.to_string()[..8])
        } else {
            store.history.profile.name.clone()
        };
        members.insert(
            local,
            Member {
                label: self_name,
                address: compact_address(self.inner.own_address()),
            },
        );
        for peer in &peers {
            let contact = store
                .history
                .contacts
                .get(peer)
                .context("group members must be your contacts")?;
            members.insert(
                *peer,
                Member {
                    label: contact.label.clone(),
                    address: compact_address(contact.address.clone()),
                },
            );
        }
        let id = random_hex::<16>()?;
        let roster = GroupRoster {
            id: id.clone(),
            label,
            owner: local,
            members,
            revision: 0,
            admins: BTreeSet::new(),
        };
        roster.check_wire()?;
        let mut next = store.history.clone();
        next.groups.insert(
            id.clone(),
            Group {
                roster,
                invitations: peers,
                messages: Vec::new(),
                removals: BTreeMap::new(),
                removed: false,
            },
        );
        store.save(next)?;
        self.inner.queued.notify_one();
        Ok(id)
    }

    pub fn group_conversation(&self, id: &str, before: Option<usize>) -> Result<GroupConversation> {
        self.group_window(id, before, 60)
    }

    pub(super) fn group_window(&self, id: &str, before: Option<usize>, limit: usize) -> Result<GroupConversation> {
        let store = self.inner.store.lock().unwrap();
        let group = store.history.groups.get(id).context("group not found")?;
        let total = group.messages.len();
        let end = before.unwrap_or(total).min(total);
        let local = self.inner.local_id();
        let page = &group.messages[end.saturating_sub(limit.clamp(1, 480))..end];
        let messages = page.iter()
            .map(|message| {
                let author_label = group_label(&store.history, &group.roster, message.author);
                let recipient_count = message.audience.as_ref().map_or_else(
                    || group.roster.members.len().saturating_sub(1),
                    BTreeSet::len,
                );
                GroupMessageView {
                    id: message.id.clone(),
                    author: message.author,
                    author_label,
                    text: message.text.clone(),
                    time: message.time,
                    outgoing: message.author == local,
                    delivered_count: recipient_count.saturating_sub(message.pending.len()),
                    recipient_count,
                    attachment: message.attachment.clone(),
                    reply_to: message.reply_to.clone(),
                    marks: message.marks.clone(),
                }
            })
            .collect();
        Ok(GroupConversation {
            total,
            end,
            messages,
            typing: self.inner.typing_names(&store.history, id),
            active: !group.removed && group.roster.members.contains_key(&local),
            quotes: excerpts(
                page.iter().filter_map(|message| message.reply_to.as_ref()),
                group.messages.iter().map(GroupMessage::entry),
            ),
        })
    }

    pub(super) fn search_group(&self, id: &str, query: &str) -> Result<Vec<MessageExcerpt>> {
        let store = self.inner.store.lock().unwrap();
        let group = store.history.groups.get(id).context("group not found")?;
        Ok(search(query, group.messages.iter().map(GroupMessage::entry)))
    }

    pub fn group_details(&self, id: &str) -> Result<GroupDetails> {
        let store = self.inner.store.lock().unwrap();
        let group = store.history.groups.get(id).context("group not found")?;
        let local = self.inner.local_id();
        let role = if group.removed {
            GroupRole::FormerMember
        } else {
            group.roster.role(local)
        };
        let mut members: Vec<_> = group
            .roster
            .members
            .keys()
            .copied()
            .map(|id| GroupPerson {
                id,
                label: group_label(&store.history, &group.roster, id),
                role: group.roster.role(id),
                is_self: id == local,
                avatar: if id == local {
                    store.history.profile.avatar.clone()
                } else {
                    store
                        .history
                        .contacts
                        .get(&id)
                        .and_then(|c| c.profile.as_ref())
                        .and_then(|p| p.avatar.clone())
                },
            })
            .collect();
        members.sort_by_key(|member| {
            (
                member.role != GroupRole::Owner,
                member.role != GroupRole::Admin,
                member.label.to_lowercase(),
            )
        });
        let mut add_candidates: Vec<_> = store
            .history
            .contacts
            .iter()
            .filter(|(id, _)| role == GroupRole::Owner && !group.roster.members.contains_key(*id))
            .map(|(&id, contact)| GroupPerson {
                id,
                label: contact.label.clone(),
                role: GroupRole::Member,
                is_self: false,
                avatar: contact.profile.as_ref().and_then(|p| p.avatar.clone()),
            })
            .collect();
        add_candidates.sort_by_key(|member| member.label.to_lowercase());
        Ok(GroupDetails {
            label: group.roster.label.clone(),
            revision: group.roster.revision,
            role,
            members,
            add_candidates,
        })
    }

    pub async fn manage_group(&self, id: &str, revision: u64, change: GroupChange) -> Result<()> {
        let address = {
            let mut store = self.inner.store.lock().unwrap();
            let local = self.inner.local_id();
            let group = store.history.groups.get(id).context("group not found")?;
            ensure!(
                !group.removed && group.roster.members.contains_key(&local),
                "you are no longer in this group"
            );
            ensure!(
                group.roster.revision == revision,
                "group changed; reopen the member list and try again"
            );
            let owner = group.roster.owner;
            if owner == local {
                return self
                    .inner
                    .owner_group_change(&mut store, local, id, revision, change);
            }
            group.roster.authorize(local, &change)?;
            store
                .history
                .contacts
                .get(&owner)
                .map(|contact| contact.address.clone())
                .or_else(|| {
                    group
                        .roster
                        .members
                        .get(&owner)
                        .map(|member| member.address.clone())
                })
                .context("group owner address is missing")?
        };
        match self
            .inner
            .request(
                address,
                Request::GroupManage {
                    group: id.to_owned(),
                    revision,
                    change,
                },
            )
            .await
        {
            Ok(Receipt::Saved) => Ok(()),
            Ok(Receipt::GroupChangeDenied(reason)) => bail!("{reason}"),
            Ok(_) => bail!("group owner did not accept the change"),
            Err(error) => {
                Err(error).context("group owner is unreachable; try again when they are online")
            }
        }
    }

    pub fn send_group(&self, group: &str, id: String, text: String) -> Result<()> {
        self.enqueue_group(group, id, text, None, None, None)
    }

    pub(super) fn enqueue_group(
        &self,
        group: &str,
        id: String,
        text: String,
        attachment: Option<Attachment>,
        reply_to: Option<MessageRef>,
        expected_revision: Option<u64>,
    ) -> Result<()> {
        let mut store = self.inner.store.lock().unwrap();
        let local = self.inner.local_id();
        let mut next = store.history.clone();
        let group = next.groups.get_mut(group).context("group not found")?;
        ensure!(expected_revision.is_none_or(|r| r == group.roster.revision), "group membership changed");
        ensure!(!group.removed, "you are no longer in this group");
        if let Some(target) = &reply_to {
            ensure!(group.messages.iter().any(|message| message.entry().matches(target)),
                "the original message is missing from this group");
        }
        let pending = group
            .roster
            .members
            .keys()
            .copied()
            .filter(|peer| *peer != local)
            .collect();
        if group.append(local, id, text, attachment, reply_to, ContentVersion::default(), pending)? {
            next.charge_send(now())?;
            store.save(next)?;
            self.inner.queued.notify_one();
        }
        Ok(())
    }

    pub async fn attach_group(
        &self,
        group: &str,
        name: &str,
        source: tokio::fs::File,
    ) -> Result<String> {
        self.attach_group_media(group, name, source, None).await
    }

    pub(super) async fn attach_group_media(
        &self,
        group: &str,
        name: &str,
        source: tokio::fs::File,
        voice: Option<VoiceNote>,
    ) -> Result<String> {
        ensure!(
            self.inner
                .store
                .lock()
                .unwrap()
                .history
                .groups
                .get(group)
                .is_some_and(|group| !group.removed),
            "group is unavailable"
        );
        let local = self.inner.local_id();
        let id = random_hex::<16>()?;
        let path = self.inner.group_file_path(group, local, &id, true);
        let mut attachment = self.inner.stage_file(&path, local, name, source).await?;
        attachment.voice = voice;
        if let Err(error) = attachment.validate() {
            let _ = tokio::fs::remove_file(path).await;
            return Err(error);
        }
        if let Err(error) =
            self.enqueue_group(group, id.clone(), format!("File: {name}"), Some(attachment), None, None)
        {
            let _ = tokio::fs::remove_file(path).await;
            return Err(error);
        }
        Ok(id)
    }

    pub(super) async fn download_group(
        &self,
        group: &str,
        author: EndpointId,
        id: &str,
    ) -> Result<PathBuf> {
        self.download_group_into(group, author, id, None).await.map(|(path, _)| path)
    }

    pub(super) async fn download_group_into(
        &self,
        group: &str,
        author: EndpointId,
        id: &str,
        preview: Option<&mut tokio::fs::File>,
    ) -> Result<(PathBuf, bool)> {
        ensure!(
            is_hex_id(group) && is_hex_id(id),
            "invalid group attachment ID"
        );
        ensure!(
            author != self.inner.local_id(),
            "this device sent the file"
        );
        let path = self.inner.group_file_path(group, author, id, false);
        self.inner.group_offer(group, author, id)?;
        if tokio::fs::try_exists(&path).await? {
            return Ok((path, false));
        }
        let (address, file) = self.inner.group_attachment(group, author, id)?;
        self.inner
            .receive_file(
                address,
                Request::GroupFetch {
                    group: group.to_owned(),
                    id: id.to_owned(),
                },
                path,
                self.inner.group_file_key(group, author, id),
                file,
                preview,
            )
            .await
    }

    pub async fn save_group_attachment(
        &self,
        group: &str,
        author: EndpointId,
        id: &str,
        output: &Path,
    ) -> Result<()> {
        ensure!(
            !tokio::fs::try_exists(output).await?,
            "output already exists"
        );
        let path = self.download_group(group, author, id).await?;
        sealed::export(&path, output, &self.inner.group_file_key(group, author, id)).await
    }

    #[cfg(target_os = "android")]
    pub async fn export_group_attachment(
        &self,
        group: &str,
        author: EndpointId,
        id: &str,
        destination: tokio::fs::File,
    ) -> Result<()> {
        ensure!(
            is_hex_id(group) && is_hex_id(id),
            "invalid group attachment ID"
        );
        self.inner.group_offer(group, author, id)?;
        let path = self.inner.group_file_path(group, author, id, false);
        sealed::export_to_file(
            &path,
            destination,
            &self.inner.group_file_key(group, author, id),
        )
        .await?;
        Ok(())
    }
}

impl GroupRoster {
    fn role(&self, peer: EndpointId) -> GroupRole {
        if self.owner == peer {
            GroupRole::Owner
        } else if self.admins.contains(&peer) {
            GroupRole::Admin
        } else if self.members.contains_key(&peer) {
            GroupRole::Member
        } else {
            GroupRole::FormerMember
        }
    }

    fn authorize(&self, actor: EndpointId, change: &GroupChange) -> Result<()> {
        let role = self.role(actor);
        let allowed = match change {
            GroupChange::Rename { .. } => matches!(role, GroupRole::Owner | GroupRole::Admin),
            GroupChange::Add { .. } | GroupChange::SetAdmin { .. } => role == GroupRole::Owner,
            GroupChange::Remove { member } => {
                *member != self.owner
                    && *member != actor
                    && (role == GroupRole::Owner
                        || (role == GroupRole::Admin && self.role(*member) == GroupRole::Member))
            }
            GroupChange::Leave => matches!(role, GroupRole::Member | GroupRole::Admin),
        };
        ensure!(allowed, "your group role cannot make this change");
        Ok(())
    }

    fn check_wire(&self) -> Result<()> {
        ensure!(
            serde_json::to_vec(&Request::GroupInvite {
                roster: self.clone()
            })?
            .len()
                <= MAX_FRAME,
            "group invitation is too large"
        );
        Ok(())
    }
}

pub(super) fn group_label(history: &History, roster: &GroupRoster, id: EndpointId) -> String {
    history
        .contacts
        .get(&id)
        .map(|contact| contact.label.clone())
        .or_else(|| roster.members.get(&id).map(|member| member.label.clone()))
        .unwrap_or_else(|| format!("Device {}", &id.to_string()[..8]))
}

impl Group {
    fn file_message(&self, author: EndpointId, id: &str) -> Result<&GroupMessage> {
        self.messages
            .iter()
            .find(|message| {
                message.author == author && message.id == id && message.attachment.is_some()
            })
            .context("file offer not found")
    }

    fn reconcile_pending(&mut self, allowed: &BTreeSet<EndpointId>) {
        for message in &mut self.messages {
            let audience = message.audience.get_or_insert_with(|| {
                self.roster
                    .members
                    .keys()
                    .copied()
                    .filter(|member| *member != message.author)
                    .collect()
            });
            message.pending.retain(|peer| {
                if allowed.contains(peer) {
                    true
                } else {
                    audience.remove(peer);
                    false
                }
            });
        }
    }

    fn append(
        &mut self,
        author: EndpointId,
        id: String,
        text: String,
        attachment: Option<Attachment>,
        reply_to: Option<MessageRef>,
        content: ContentVersion,
        pending: BTreeSet<EndpointId>,
    ) -> Result<bool> {
        ensure!(is_hex_id(&id), "invalid group message ID");
        validate_text(&text)?;
        validate_reply(&reply_to, author, &id)?;
        content.validate(&text, &attachment, &reply_to)?;
        if let Some(file) = &attachment {
            file.validate()?;
        }
        ensure!(
            self.roster.members.contains_key(&author),
            "sender is not in this group"
        );
        if let Some(previous) = self
            .messages
            .iter()
            .find(|msg| msg.author == author && msg.id == id)
        {
            ensure!(
                !previous.marks.content.is_original() || !content.is_original() ||
                    (previous.text == text && previous.attachment == attachment && previous.reply_to == reply_to),
                "message ID is already in use"
            );
            return Ok(false);
        }
        self.messages.push(GroupMessage {
            id,
            author,
            time: now(),
            text,
            attachment,
            reply_to,
            marks: MessageMarks::from_content(content),
            pending,
            audience: Some(
                self.roster
                    .members
                    .keys()
                    .copied()
                    .filter(|member| *member != author)
                    .collect(),
            ),
        });
        Ok(true)
    }
}

impl Inner {
    pub(super) fn owner_group_change(
        &self,
        store: &mut Store,
        actor: EndpointId,
        id: &str,
        revision: u64,
        change: GroupChange,
    ) -> Result<()> {
        let local = self.local_id();
        let mut next = store.history.clone();
        let group = next.groups.get_mut(id).context("group not found")?;
        ensure!(
            group.roster.owner == local,
            "only the owner can publish roster changes"
        );
        ensure!(
            group.roster.revision == revision,
            "group changed; reopen the member list and try again"
        );
        group.roster.authorize(actor, &change)?;

        let mut roster = group.roster.clone();
        let removed = match change {
            GroupChange::Rename { label } => {
                roster.label = checked_label(&label)?.context("enter a group name")?;
                None
            }
            GroupChange::Add { member } => {
                let contact = next
                    .contacts
                    .get(&member)
                    .context("add this person as a contact first")?;
                ensure!(
                    !roster.members.contains_key(&member),
                    "already a group member"
                );
                ensure!(roster.members.len() < MEMBER_LIMIT, "group is full");
                roster.members.insert(
                    member,
                    Member {
                        label: contact.label.clone(),
                        address: compact_address(contact.address.clone()),
                    },
                );
                group.removals.remove(&member);
                None
            }
            GroupChange::SetAdmin { member, enabled } => {
                ensure!(
                    member != local && roster.members.contains_key(&member),
                    "choose a current member"
                );
                if enabled {
                    roster.admins.insert(member);
                } else {
                    roster.admins.remove(&member);
                }
                None
            }
            GroupChange::Remove { member } => Some(member),
            GroupChange::Leave => Some(actor),
        };
        roster.revision = roster
            .revision
            .checked_add(1)
            .context("group revision overflow")?;
        if let Some(member) = removed {
            let old = roster
                .members
                .remove(&member)
                .context("member already left")?;
            roster.admins.remove(&member);
            group.removals.insert(
                member,
                Removal {
                    address: old.address,
                    revision: roster.revision,
                },
            );
        }
        roster.check_wire()?;
        let members = roster.members.keys().copied().collect();
        group.reconcile_pending(&members);
        group.invitations = roster
            .members
            .keys()
            .copied()
            .filter(|peer| *peer != local)
            .collect();
        group.roster = roster;
        next.prune_group_reads(local);
        store.save(next)?;
        self.queued.notify_one();
        Ok(())
    }

    pub(super) fn accept_group_invite(
        &self,
        store: &mut Store,
        peer: EndpointId,
        roster: GroupRoster,
    ) -> Result<Receipt> {
        let local = self.local_id();
        if !store.history.contacts.contains_key(&peer) || roster.owner != peer {
            return Ok(Receipt::ContactRequired);
        }
        ensure!(
            is_hex_id(&roster.id) && checked_label(&roster.label)?.is_some(),
            "invalid group invitation"
        );
        ensure!(
            (2..=MEMBER_LIMIT).contains(&roster.members.len())
                && roster.members.contains_key(&local)
                && roster.members.contains_key(&peer)
                && roster
                    .admins
                    .iter()
                    .all(|admin| *admin != peer && roster.members.contains_key(admin)),
            "invalid group roster"
        );
        for (id, member) in &roster.members {
            ensure!(
                member.address.id == *id && checked_label(&member.label)?.is_some(),
                "invalid group member"
            );
        }
        let mut next = store.history.clone();
        if let Some(existing) = next.groups.get_mut(&roster.id) {
            ensure!(
                existing.roster.owner == peer,
                "only the group owner can update its roster"
            );
            if roster.revision <= existing.roster.revision {
                ensure!(
                    roster.revision < existing.roster.revision || existing.roster == roster,
                    "group roster does not match this revision"
                );
                return Ok(Receipt::Saved);
            }
            existing.reconcile_pending(&roster.members.keys().copied().collect());
            existing.roster = roster;
            existing.removed = false;
            next.prune_group_reads(local);
            store.save(next)?;
            self.queued.notify_one();
        } else {
            ensure!(next.groups.len() < GROUP_LIMIT, "group list is full");
            if let Some(marker) = next.unseen_group_removals.get(&roster.id) {
                ensure!(marker.owner == peer, "group owner does not match");
                if marker.revision >= roster.revision {
                    return Ok(Receipt::Saved);
                }
                next.unseen_group_removals.remove(&roster.id);
            }
            let target = roster.id.clone();
            next.groups.insert(
                roster.id.clone(),
                Group {
                    roster,
                    invitations: BTreeSet::new(),
                    messages: Vec::new(),
                    removals: BTreeMap::new(),
                    removed: false,
                },
            );
            store.save(next)?;
            let _ = self.notices.try_send(NoticeEvent { kind: Notice::Group, target, video: false });
        }
        Ok(Receipt::Saved)
    }

    pub(super) fn accept_group_removal(
        &self,
        store: &mut Store,
        peer: EndpointId,
        id: &str,
        revision: u64,
    ) -> Result<Receipt> {
        let mut next = store.history.clone();
        let Some(group) = next.groups.get_mut(id) else {
            if store.history.contacts.contains_key(&peer) && is_hex_id(id) {
                let replace = next
                    .unseen_group_removals
                    .get(id)
                    .is_some_and(|marker| marker.owner == peer && marker.revision < revision);
                if replace
                    || (!next.unseen_group_removals.contains_key(id)
                        && next.unseen_group_removals.len() < GROUP_LIMIT * 2)
                {
                    next.unseen_group_removals.insert(
                        id.to_owned(),
                        RemovalMarker {
                            owner: peer,
                            revision,
                        },
                    );
                    store.save(next)?;
                }
            }
            return Ok(Receipt::Saved);
        };
        ensure!(
            group.roster.owner == peer,
            "only the group owner can remove members"
        );
        if revision > group.roster.revision {
            group.reconcile_pending(&BTreeSet::new());
            group.roster.revision = revision;
            group.removed = true;
            next.prune_group_reads(self.local_id());
            store.save(next)?;
        }
        Ok(Receipt::Saved)
    }

    pub(super) fn accept_group_text(
        &self,
        store: &mut Store,
        peer: EndpointId,
        group_id: &str,
        revision: u64,
        id: String,
        text: String,
        attachment: Option<Attachment>,
        reply_to: Option<MessageRef>,
        content: ContentVersion,
    ) -> Result<Receipt> {
        let mut next = store.history.clone();
        let Some(group) = next.groups.get_mut(group_id) else {
            return Ok(Receipt::ContactRequired);
        };
        if group.removed || group.roster.revision != revision {
            return Ok(Receipt::ContactRequired);
        }
        let notice = if attachment.is_some() {
            Notice::Attachment
        } else {
            Notice::Message
        };
        let position = group.messages.len();
        if group.append(peer, id, text, attachment, reply_to, content, BTreeSet::new())? {
            let notify = next.record_incoming(group_id, position);
            store.save(next)?;
            if notify {
                let _ = self.notices.try_send(NoticeEvent { kind: notice, target: group_id.to_owned(), video: false });
            }
        }
        Ok(Receipt::Saved)
    }

    pub(super) fn group_upload(
        &self,
        peer: EndpointId,
        id: &str,
        file_id: &str,
    ) -> Result<OutgoingFile> {
        let local = self.local_id();
        ensure!(
            is_hex_id(id) && is_hex_id(file_id),
            "invalid group attachment ID"
        );
        let store = self.store.lock().unwrap();
        let group = store.history.groups.get(id).context("group not found")?;
        ensure!(
            !group.removed && group.roster.members.contains_key(&peer),
            "recipient is not in this group"
        );
        let message = group.file_message(local, file_id)?;
        ensure!(
            message
                .audience
                .as_ref()
                .is_none_or(|audience| audience.contains(&peer)),
            "file was not offered to this member"
        );
        Ok(OutgoingFile {
            path: self.group_file_path(id, local, file_id, true),
            holder: local,
            file: message.attachment.clone().context("file offer not found")?,
        })
    }

    fn group_offer(&self, group: &str, author: EndpointId, id: &str) -> Result<()> {
        let store = self.store.lock().unwrap();
        store
            .history
            .groups
            .get(group)
            .context("group not found")?
            .file_message(author, id)?;
        Ok(())
    }

    pub(super) fn media_group_offer(
        &self,
        group: &str,
        author: EndpointId,
        id: &str,
    ) -> Result<Attachment> {
        ensure!(
            is_hex_id(group) && is_hex_id(id),
            "invalid group attachment"
        );
        let store = self.store.lock().unwrap();
        let group = store.history.groups.get(group).context("group not found")?;
        group
            .file_message(author, id)?
            .attachment
            .clone()
            .context("voice note not found")
    }

    pub(super) fn group_attachment(
        &self,
        group: &str,
        author: EndpointId,
        id: &str,
    ) -> Result<(EndpointAddr, Attachment)> {
        let store = self.store.lock().unwrap();
        let group = store.history.groups.get(group).context("group not found")?;
        ensure!(!group.removed, "you are no longer in this group");
        let member = group
            .roster
            .members
            .get(&author)
            .context("sender is no longer in this group")?;
        let address = store
            .history
            .contacts
            .get(&author)
            .map(|contact| &contact.address)
            .unwrap_or(&member.address);
        let file = group
            .file_message(author, id)?
            .attachment
            .clone()
            .context("file offer not found")?;
        Ok((address.clone(), file))
    }

    pub(super) fn group_file_path(
        &self,
        group: &str,
        author: EndpointId,
        id: &str,
        outgoing: bool,
    ) -> PathBuf {
        let extension = if outgoing { "age" } else { "szw" };
        self.file_root
            .join("groups")
            .join(group)
            .join(author.to_string())
            .join(format!("{id}.{extension}"))
    }

    pub(super) fn group_file_key(&self, group: &str, author: EndpointId, id: &str) -> SecretString {
        self.incoming_file_key(author, &format!("{group}:{id}"))
    }
}

impl Group {
    pub(super) fn message_count(&self) -> usize {
        self.messages.len()
    }

    pub(super) fn incoming_between(&self, local: EndpointId, start: usize, end: usize) -> usize {
        self.messages[start..end].iter().filter(|message| message.author != local).count()
    }
}

fn compact_address(address: EndpointAddr) -> EndpointAddr {
    let id = address.id;
    EndpointAddr {
        id,
        addrs: address.addrs.into_iter().take(6).collect(),
    }
}
