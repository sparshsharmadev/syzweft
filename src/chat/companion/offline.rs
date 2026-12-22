use super::*;

// A grant is only usable over a connection authenticated as this desktop,
// with the intended recipient and (for groups) the same roster revision.
#[derive(Clone, Serialize, Deserialize)]
pub(in crate::chat) struct Grant {
    pub(in crate::chat) owner: EndpointId,
    pub(in crate::chat) group: Option<(String, u64)>,
    expires: u64,
    signature: String,
}
impl Grant {
    fn payload(&self, desktop: EndpointId, recipient: EndpointId) -> Result<Vec<u8>> {
        let mut bytes = b"syzweft/desktop-text-grant/1\0".to_vec();
        bytes.extend(serde_json::to_vec(&(
            self.owner,
            desktop,
            recipient,
            self.expires,
            &self.group,
        ))?);
        Ok(bytes)
    }
    pub(in crate::chat) fn verify(&self, desktop: EndpointId, recipient: EndpointId) -> Result<()> {
        let t = now();
        ensure!(
            self.expires > t && self.expires <= t + SESSION.as_secs() + 60,
            "Desktop permission expired"
        );
        let sig = URL_SAFE_NO_PAD.decode(&self.signature)?;
        self.owner.verify(
            &self.payload(desktop, recipient)?,
            &iroh::Signature::from_bytes(sig.as_slice().try_into()?),
        )?;
        Ok(())
    }
}
#[derive(Clone, Serialize, Deserialize)]
struct Route {
    address: EndpointAddr,
    grant: Grant,
}
type Routes = BTreeMap<String, Vec<Route>>;

impl Chat {
    pub async fn companion_apply(
        &self,
        action: Action,
        permission: Option<(EndpointId, u64)>,
    ) -> Result<Value> {
        let snapshot = matches!(action, Action::Snapshot);
        let mut result = self.apply(action).await?;
        if let Some((desktop, expires)) = permission.filter(|_| snapshot) {
            let key = self.inner.endpoint.secret_key();
            let owner = key.public();
            let mut routes = Routes::new();
            {
                let store = self.inner.store.lock().unwrap();
                let history = &store.history;
                let mut add = |target: String, address: &EndpointAddr, group| {
                    if address.id != owner && !history.blocked.contains_key(&address.id) {
                        routes.entry(target).or_default().push(Route {
                            address: address.clone(),
                            grant: Grant {
                                owner,
                                group,
                                expires,
                                signature: String::new(),
                            },
                        });
                    }
                };
                for (peer, c) in &history.contacts {
                    add(peer.to_string(), &c.address, None);
                }
                for (id, g) in &history.groups {
                    if !g.removed {
                        for member in g.roster.members.values() {
                            add(
                                id.clone(),
                                &member.address,
                                Some((id.clone(), g.roster.revision)),
                            );
                        }
                    }
                }
            }
            for route in routes.values_mut().flatten() {
                route.grant.signature = URL_SAFE_NO_PAD.encode(
                    key.sign(&route.grant.payload(desktop, route.address.id)?)
                        .to_bytes(),
                );
            }
            result["_routes"] = serde_json::to_value(routes)?;
        }
        Ok(result)
    }
}

#[derive(Default)]
pub(super) struct Cache {
    snapshot: Value,
    pages: BTreeMap<String, Value>,
    routes: Routes,
    pending: std::collections::VecDeque<Value>,
}
fn target(v: &Value) -> &str {
    v["peer"]
        .as_str()
        .or_else(|| v["group"].as_str())
        .unwrap_or("")
}
impl Cache {
    fn page(&self, key: &str) -> Value {
        let mut page =
            self.pages.get(key).cloned().unwrap_or_else(
                || json!({"messages":[],"quotes":{},"active":true,"total":0,"end":0}),
            );
        page["typing"] = json!([]);
        page
    }
    fn remember(&mut self, request: &Value, reply: &mut Value) -> Result<()> {
        match request["action"].as_str() {
            Some("snapshot") => {
                if let Some(routes) = reply.as_object_mut().and_then(|v| v.remove("_routes")) {
                    self.routes = serde_json::from_value(routes)?;
                }
                self.snapshot = reply.clone();
            }
            Some("conversation" | "group_conversation") if request["before"].is_null() => {
                let key = target(request);
                if self.pages.len() >= 12 && !self.pages.contains_key(key) {
                    self.pages.pop_first();
                }
                self.pages.insert(key.into(), reply.clone());
            }
            _ => {}
        }
        Ok(())
    }
}

impl Desktop {
    pub async fn call(&self, mut request: Value) -> Result<Value> {
        ensure!(self.status() != "expired", "Link expired");
        ensure!(
            serde_json::to_vec(&request)?.len() <= MAX_FRAME,
            "Message too large"
        );
        let action = request["action"].as_str().unwrap_or("").to_owned();
        let sending = matches!(action.as_str(), "send" | "send_group");
        let _guard = if sending {
            Some(self.sending.lock().await)
        } else {
            None
        };
        if action == "snapshot" && self.status() == "connected" {
            if let Ok(_guard) = self.sending.try_lock() {
                // Replay with the original message ID. The phone and recipients
                // both deduplicate if an acknowledgement was lost.
                for _ in 0..8 {
                    let Some(item) = self.cache.lock().unwrap().pending.front().cloned() else {
                        break;
                    };
                    let Ok(reply) = self.rpc(&item).await else {
                        break;
                    };
                    let mut cache = self.cache.lock().unwrap();
                    cache.pending.pop_front();
                    if reply.get("error").is_some() {
                        cache.pending.push_back(item);
                        break;
                    }
                }
            }
        }
        ensure!(self.status() != "expired", "Link expired");
        let live = self.rpc(&request).await;
        ensure!(self.status() != "expired", "Link expired");
        if let Ok(mut reply) = live {
            if let Some(e) = reply["error"].as_str() {
                bail!("{e}")
            }
            let mut cache = self.cache.lock().unwrap();
            cache.remember(&request, &mut reply)?;
            if action == "snapshot" {
                reply["pc_pending"] = json!(cache.pending.len());
            }
            return Ok(reply);
        }
        let key = target(&request).to_owned();
        let routes = {
            let cache = self.cache.lock().unwrap();
            ensure!(cache.snapshot["companion"] == true, "Waiting for phone");
            match action.as_str() {
                "snapshot" => {
                    let mut snapshot = cache.snapshot.clone();
                    snapshot["phone_offline"] = json!(true);
                    snapshot["pc_pending"] = json!(cache.pending.len());
                    return Ok(snapshot);
                }
                "conversation" | "group_conversation" => {
                    ensure!(
                        request["before"].is_null(),
                        "Older messages require your phone"
                    );
                    return Ok(cache.page(&key));
                }
                "typing" | "mark_read" => return Ok(Value::Null),
                "send" | "send_group" => {}
                _ => bail!("Reconnect your phone for this action"),
            }
            ensure!(
                cache.pending.len() < 512,
                "Reconnect your phone to sync sent texts first"
            );
            ensure!(
                !cache.snapshot["contacts"]
                    .as_array()
                    .into_iter()
                    .flatten()
                    .any(|c| c["id"] == key && c["blocked"] == true),
                "Contact blocked"
            );
            let list = if action == "send_group" {
                "groups"
            } else {
                "contacts"
            };
            ensure!(
                cache.snapshot[list]
                    .as_array()
                    .into_iter()
                    .flatten()
                    .any(|c| c["id"] == key),
                "Chat unavailable"
            );
            cache
                .routes
                .get(&key)
                .cloned()
                .context("Reconnect your phone to enable direct sending for this chat")?
        };
        let (id, text, reply_to) = match serde_json::from_value::<Action>(request.clone())? {
            Action::Send {
                id, text, reply_to, ..
            }
            | Action::SendGroup {
                id, text, reply_to, ..
            } => (id, text, reply_to),
            _ => bail!("Text only"),
        };
        validate_text(&text)?;
        ensure!(is_hex_id(&id), "Invalid message ID");
        let first = &routes.first().context("No recipients")?.grant;
        let owner = first.owner;
        validate_reply(&reply_to, owner, &id)?;
        if let Some((_, revision)) = &first.group {
            request["expected_revision"] = json!(revision);
        }
        let count = routes.len();
        let mut jobs = JoinSet::new();
        for Route { mut address, grant } in routes {
            grant.verify(self.endpoint.id(), address.id)?;
            address.addrs.retain(|a| a.is_ip());
            if let Some(r) = self.relay.clone() {
                address = address.with_relay_url(r);
            }
            let bytes = serde_json::to_vec(&Request::DesktopText {
                grant,
                id: id.clone(),
                text: text.clone(),
                reply_to: reply_to.clone(),
            })?;
            ensure!(bytes.len() <= MAX_FRAME, "Message too large");
            let ep = self.endpoint.clone();
            jobs.spawn(async move {
                timeout(CONTROL_TIMEOUT, async {
                    let c = ep.connect(address, PROTOCOL).await?;
                    ensure!(hybrid_key_exchange(&c), "Unsupported connection");
                    let (mut tx, mut rx) = c.open_bi().await?;
                    tx.write_all(&bytes).await?;
                    tx.finish()?;
                    let receipt: Receipt = serde_json::from_slice(&rx.read_to_end(128).await?)?;
                    Ok::<_, anyhow::Error>(matches!(receipt, Receipt::Saved))
                })
                .await
            });
        }
        let mut saved = 0;
        while let Some(result) = jobs.join_next().await {
            if matches!(result, Ok(Ok(Ok(true)))) {
                saved += 1;
            }
        }
        ensure!(
            saved > 0,
            "No delivery confirmation. Check that the recipient is online and has updated Syzweft."
        );
        let message = json!({"author":owner,"id":id,"time":now(),"text":text,"reply_to":reply_to,"outgoing":true,"delivered":saved==count,"delivered_count":saved,"recipient_count":count});
        let mut cache = self.cache.lock().unwrap();
        let mut page = cache.page(&key);
        let messages = page["messages"]
            .as_array_mut()
            .context("Invalid conversation")?;
        if !messages
            .iter()
            .any(|m| m["id"] == id && m["outgoing"] == true)
        {
            messages.push(message.clone());
            let len = messages.len();
            page["end"] = json!(len);
            page["total"] = json!(len);
            cache.pages.insert(key.clone(), page);
            cache.pending.push_back(request);
            for list in ["groups", "contacts"] {
                if let Some(rows) = cache.snapshot[list].as_array_mut() {
                    if let Some(row) = rows.iter_mut().find(|row| row["id"] == key) {
                        row["last"] = message.clone();
                    }
                }
            }
        }
        Ok(Value::Null)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn pc_delivers_without_phone_then_syncs_once() -> Result<()> {
        let net = ChatNetwork {
            direct_only: true,
            ..Default::default()
        };
        let dir = tempfile::tempdir()?;
        let open = |name: &str| {
            Chat::open_with_network(dir.path().join(name), SecretKey::generate(), net.clone())
        };
        let alice = Arc::new(open("alice").await?);
        let bob = open("bob").await?;
        let carol = open("carol").await?;
        let local = alice.inner.endpoint.id();
        let peer = alice.pair(&bob.snapshot()?.invite, "Bob").await?;
        let third = alice.pair(&carol.snapshot()?.invite, "Carol").await?;
        let group = alice.create_group("Friends", vec![peer, third])?;
        timeout(Duration::from_secs(12), async {
            while bob.group_conversation(&group, None).is_err()
                || carol.group_conversation(&group, None).is_err()
            {
                tokio::time::sleep(Duration::from_millis(100)).await;
            }
        })
        .await?;
        let (pc, qr) = Desktop::start(net.clone()).await?;
        let a = alice.clone();
        let phone = Phone::approve(qr["link"].as_str().unwrap(), net, move |action, grant| {
            let a = a.clone();
            async move { a.companion_apply(action, grant).await }
        })
        .await?;
        let snapshot = json!({"action":"snapshot"});
        assert!(pc.call(snapshot.clone()).await?.get("_routes").is_none());
        let mut grant = pc.cache.lock().unwrap().routes[&peer.to_string()][0]
            .grant
            .clone();
        assert!(grant.verify(third, peer).is_err());
        assert!(grant.verify(pc.endpoint.id(), third).is_err());
        grant.group = Some((group.clone(), 1));
        assert!(grant.verify(pc.endpoint.id(), peer).is_err());
        let conn = pc.state.lock().unwrap().connection.take().unwrap();
        conn.close(1u32.into(), b"outage");
        assert_eq!(pc.call(snapshot.clone()).await?["phone_offline"], true);
        pc.call(json!({"action":"send","peer":peer,"id":"b".repeat(32),"text":"From PC"}))
            .await?;
        pc.call(json!({"action":"send_group","group":group,"id":"c".repeat(32),"text":"Hi both"}))
            .await?;
        assert_eq!(bob.conversation(local, None)?.messages[0].text, "From PC");
        assert_eq!(
            bob.group_conversation(&group, None)?.messages[0].author,
            local
        );
        assert_eq!(
            carol.group_conversation(&group, None)?.messages[0].text,
            "Hi both"
        );
        assert!(alice.conversation(peer, None)?.messages.is_empty());
        assert!(alice.group_conversation(&group, None)?.messages.is_empty());
        timeout(Duration::from_secs(10), async {
            while pc.status() != "connected" {
                tokio::time::sleep(Duration::from_millis(100)).await;
            }
        })
        .await?;
        assert_eq!(pc.call(snapshot).await?["pc_pending"], 0);
        assert_eq!(alice.conversation(peer, None)?.messages.len(), 1);
        assert_eq!(alice.group_conversation(&group, None)?.messages.len(), 1);
        timeout(Duration::from_secs(10), async {
            while !alice.conversation(peer, None).unwrap().messages[0].delivered
                || alice.group_conversation(&group, None).unwrap().messages[0].delivered_count != 2
            {
                tokio::time::sleep(Duration::from_millis(100)).await;
            }
        })
        .await?;
        assert_eq!(bob.conversation(local, None)?.messages.len(), 1);
        assert_eq!(bob.group_conversation(&group, None)?.messages.len(), 1);
        phone.disconnect().await;
        assert!(pc.call(json!({"action":"snapshot"})).await.is_err());
        Ok(())
    }
}
