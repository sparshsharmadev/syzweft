use std::collections::BTreeSet;

use super::*;

const RECEIPT_BATCH: usize = 64;
const TYPING_INTERVAL: Duration = Duration::from_secs(2);
const TYPING_LIFETIME: Duration = Duration::from_secs(5);

#[derive(Clone, Copy, Deserialize, PartialEq, Serialize)]
pub struct ChatPrivacy {
    pub typing: bool,
    pub receipts: bool,
}

impl Default for ChatPrivacy {
    fn default() -> Self {
        Self {
            typing: false,
            receipts: false,
        }
    }
}

pub(super) type PendingReads = BTreeMap<String, BTreeMap<EndpointId, BTreeSet<String>>>;

#[derive(Default)]
pub(super) struct TypingState {
    incoming: BTreeMap<String, BTreeMap<EndpointId, (u64, Instant)>>,
    last_sent: Option<Instant>,
}

#[derive(Deserialize, Serialize)]
#[serde(tag = "kind", rename_all = "snake_case")]
pub(super) enum Activity {
    Typing,
    Read { ids: Vec<String> },
}

impl History {
    fn activity_room(
        &self,
        target: &str,
        local: EndpointId,
    ) -> Result<(Option<String>, u64, BTreeMap<EndpointId, EndpointAddr>)> {
        if is_hex_id(target) {
            let group = self.groups.get(target).context("group not found")?;
            ensure!(
                !group.removed && group.roster.members.contains_key(&local),
                "group is no longer active"
            );
            let addresses = group
                .roster
                .members
                .iter()
                .filter(|(id, _)| **id != local)
                .map(|(&id, member)| {
                    let address = self
                        .contacts
                        .get(&id)
                        .map_or(&member.address, |contact| &contact.address);
                    (id, address.clone())
                })
                .collect();
            return Ok((Some(target.to_owned()), group.roster.revision, addresses));
        }
        let peer = target.parse::<EndpointId>()?;
        let contact = self.contacts.get(&peer).context("contact not found")?;
        Ok((None, 0, BTreeMap::from([(peer, contact.address.clone())])))
    }

    pub(super) fn queue_reads(
        &mut self,
        target: &str,
        local: EndpointId,
        start: usize,
        end: usize,
    ) {
        if !self.privacy.receipts {
            return;
        }
        let Ok((group, _, members)) = self.activity_room(target, local) else {
            return;
        };
        let mut seen = BTreeMap::<_, BTreeSet<_>>::new();
        if let Some(group) = group {
            for message in &self.groups[&group].messages[start..end] {
                if members.contains_key(&message.author) && !message.marks.content.deleted {
                    seen.entry(message.author)
                        .or_default()
                        .insert(message.id.clone());
                }
            }
        } else if let Some(&peer) = members.keys().next() {
            for message in &self.contacts[&peer].messages[start..end] {
                if !message.outgoing && !message.marks.content.deleted {
                    seen.entry(peer).or_default().insert(message.id.clone());
                }
            }
        }
        for (author, ids) in seen {
            self.pending_reads
                .entry(target.to_owned())
                .or_default()
                .entry(author)
                .or_default()
                .extend(ids);
        }
    }

    pub(super) fn pending_reads(&self, local: EndpointId, peer: EndpointId) -> Option<Delivery> {
        if !self.privacy.receipts {
            return None;
        }
        self.pending_reads.iter().find_map(|(target, readers)| {
            let ids: Vec<_> = readers
                .get(&peer)?
                .iter()
                .take(RECEIPT_BATCH)
                .cloned()
                .collect();
            let (group, revision, mut members) = self.activity_room(target, local).ok()?;
            Some(Delivery {
                address: members.remove(&peer)?,
                request: Request::Activity {
                    group,
                    revision,
                    activity: Activity::Read { ids: ids.clone() },
                },
                key: DeliveryKey::Read {
                    target: target.clone(),
                    ids,
                },
            })
        })
    }

    pub(super) fn acknowledge_reads(&mut self, target: &str, peer: EndpointId, ids: &[String]) {
        if let Some(peers) = self.pending_reads.get_mut(target) {
            if let Some(pending) = peers.get_mut(&peer) {
                pending.retain(|id| !ids.contains(id));
            }
            peers.retain(|_, pending| !pending.is_empty());
        }
        self.pending_reads.retain(|_, peers| !peers.is_empty());
    }

    pub(super) fn prune_group_reads(&mut self, local: EndpointId) {
        self.pending_reads.retain(|target, peers| {
            if let Some(group) = self.groups.get(target) {
                if group.removed || !group.roster.members.contains_key(&local) {
                    return false;
                }
                peers.retain(|peer, _| group.roster.members.contains_key(peer));
            }
            !peers.is_empty()
        });
    }
}

impl Chat {
    pub(super) fn set_privacy(&self, privacy: ChatPrivacy) -> Result<()> {
        let mut store = self.inner.store.lock().unwrap();
        if store.history.privacy == privacy {
            return Ok(());
        }
        let mut next = store.history.clone();
        next.privacy = privacy;
        if !privacy.receipts {
            next.pending_reads.clear();
        }
        store.save(next)?;
        if !privacy.typing {
            self.inner.typing.lock().unwrap().incoming.clear();
        }
        self.inner.privacy.send_replace(privacy);
        Ok(())
    }

    pub(super) fn publish_typing(&self, target: &str) -> Result<()> {
        let local = self.inner.endpoint.id();
        if target.parse::<EndpointId>().ok() == Some(local) {
            return Ok(());
        }
        let store = self.inner.store.lock().unwrap();
        if !store.history.privacy.typing {
            return Ok(());
        }
        if let Ok(peer) = target.parse::<EndpointId>() {
            if store.history.blocked.contains_key(&peer) {
                return Ok(());
            }
        }
        let mut typing = self.inner.typing.lock().unwrap();
        if typing
            .last_sent
            .is_some_and(|at| at.elapsed() < TYPING_INTERVAL)
        {
            return Ok(());
        }
        let (group, revision, members) = store.history.activity_room(target, local)?;
        typing.last_sent = Some(Instant::now());
        let inner = Arc::clone(&self.inner);
        let mut privacy = inner.privacy.subscribe();
        tokio::spawn(async move {
            let batch = async {
                let mut sends = JoinSet::new();
                for address in members.into_values() {
                    let inner = Arc::clone(&inner);
                    let group = group.clone();
                    sends.spawn(async move {
                        let _ = inner
                            .request(
                                address,
                                Request::Activity {
                                    group,
                                    revision,
                                    activity: Activity::Typing,
                                },
                            )
                            .await;
                    });
                }
                while sends.join_next().await.is_some() {}
            };
            tokio::select! {
                biased;
                _ = privacy.wait_for(|settings| !settings.typing) => {}
                _ = timeout(TYPING_INTERVAL, batch) => {}
            }
        });
        Ok(())
    }
}

impl Inner {
    pub(super) fn typing_names(&self, history: &History, target: &str) -> Vec<String> {
        if !history.privacy.typing {
            return Vec::new();
        }
        let Ok((group, revision, members)) = history.activity_room(target, self.endpoint.id())
        else {
            return Vec::new();
        };
        let mut state = self.typing.lock().unwrap();
        state.incoming.retain(|_, peers| {
            peers.retain(|_, (_, at)| at.elapsed() < TYPING_LIFETIME);
            !peers.is_empty()
        });
        state
            .incoming
            .get(target)
            .into_iter()
            .flatten()
            .filter(|(peer, (seen_revision, _))| {
                *seen_revision == revision && members.contains_key(*peer)
            })
            .map(|(&peer, _)| match &group {
                Some(group) => groups::group_label(history, &history.groups[group].roster, peer),
                None => history.contacts[&peer].label.clone(),
            })
            .collect()
    }

    pub(super) fn accept_activity(
        &self,
        store: &mut Store,
        peer: EndpointId,
        group: Option<String>,
        revision: u64,
        activity: Activity,
    ) -> Result<Receipt> {
        let local = self.endpoint.id();
        let target = group.clone().unwrap_or_else(|| peer.to_string());
        let Ok((room, current_revision, members)) = store.history.activity_room(&target, local)
        else {
            return Ok(Receipt::Unavailable);
        };
        if room != group || current_revision != revision || !members.contains_key(&peer) {
            return Ok(Receipt::Unavailable);
        }
        match activity {
            Activity::Typing if store.history.privacy.typing => {
                self.typing
                    .lock()
                    .unwrap()
                    .incoming
                    .entry(target)
                    .or_default()
                    .insert(peer, (revision, Instant::now()));
            }
            Activity::Read { ids } if store.history.privacy.receipts => {
                ensure!(
                    !ids.is_empty()
                        && ids.len() <= RECEIPT_BATCH
                        && ids.iter().all(|id| is_hex_id(id)),
                    "invalid read receipt batch"
                );
                let ids: BTreeSet<_> = ids.into_iter().collect();
                let mut next = store.history.clone();
                let mut changed = false;
                if let Some(group) = group {
                    for message in &mut next.groups.get_mut(&group).unwrap().messages {
                        if message.author == local
                            && message
                                .audience
                                .as_ref()
                                .is_some_and(|audience| audience.contains(&peer))
                            && !message.marks.content.deleted
                            && ids.contains(&message.id)
                        {
                            changed |= message.marks.read_by.insert(peer);
                        }
                    }
                } else {
                    for message in &mut next.contacts.get_mut(&peer).unwrap().messages {
                        if message.outgoing
                            && !message.marks.content.deleted
                            && ids.contains(&message.id)
                        {
                            changed |= message.marks.read_by.insert(peer);
                        }
                    }
                }
                if changed {
                    store.save(next)?;
                }
            }
            _ => {}
        }
        Ok(Receipt::Saved)
    }
}
