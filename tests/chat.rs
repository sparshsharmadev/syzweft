use std::{path::PathBuf, time::Duration};

use iroh::SecretKey;
use syzweft::chat::{Action, Chat, ChatNetwork, GroupChange, GroupRole, Notice};
use tokio::time::{sleep, timeout};

#[tokio::test]
async fn pairs_delivers_and_retries_across_restart() -> anyhow::Result<()> {
    let temp = tempfile::tempdir()?;
    let alice_dir = temp.path().join("alice");
    let bob_dir = temp.path().join("bob");
    let alice_key = SecretKey::generate();
    let bob_key = SecretKey::generate();
    let alice_id = alice_key.public();
    let bob_id = bob_key.public();
    let alice = Chat::open(alice_dir.clone(), alice_key.clone()).await?;
    let bob = Chat::open(bob_dir.clone(), bob_key.clone()).await?;
    let notices = bob.notices();
    let invite = bob.snapshot()?.invite;
    let share = bob.apply(Action::ShareInvite).await?;
    let link = share["link"].as_str().unwrap();
    assert_eq!(alice.pair(link, "Bob").await?, bob_id);
    let other = Chat::open(temp.path().join("other"), SecretKey::generate()).await?;
    assert!(
        other.pair(&invite, "Bob").await.is_err(),
        "invite was reused"
    );
    other.close().await;

    let first = "0123456789abcdef0123456789abcdef".to_owned();
    alice.enqueue(bob_id, first.clone(), "Hello, Bob".to_owned())?;
    alice.enqueue(bob_id, first, "Hello, Bob".to_owned())?;
    wait_for(|| alice.conversation(bob_id, None).unwrap().messages[0].delivered).await?;
    assert_eq!(bob.conversation(alice_id, None)?.messages.len(), 1);
    assert_eq!(
        timeout(Duration::from_secs(2), notices.next()).await?,
        Some(Notice::Message)
    );
    assert!(
        timeout(Duration::from_millis(120), notices.next())
            .await
            .is_err()
    );
    assert_eq!(
        bob.conversation(alice_id, None)?.messages[0].text,
        "Hello, Bob"
    );

    bob.enqueue(
        alice_id,
        "11111111111111111111111111111111".into(),
        "Hello back".into(),
    )?;
    wait_for(|| alice.conversation(bob_id, None).unwrap().total == 2).await?;
    bob.close().await;

    alice.enqueue(
        bob_id,
        "22222222222222222222222222222222".into(),
        "Saved while offline".into(),
    )?;
    assert!(!alice.conversation(bob_id, None)?.messages[2].delivered);
    alice.close().await;
    let alice = Chat::open(alice_dir.clone(), alice_key).await?;
    assert!(!alice.conversation(bob_id, None)?.messages[2].delivered);
    assert!(
        Chat::open(bob_dir.clone(), SecretKey::generate())
            .await
            .is_err()
    );
    let bob = Chat::open(bob_dir.clone(), bob_key).await?;
    alice.apply(Action::NetworkChanged).await?;
    wait_for(|| alice.conversation(bob_id, None).unwrap().messages[2].delivered).await?;
    assert_eq!(
        bob.conversation(alice_id, None)?.messages[2].text,
        "Saved while offline"
    );
    assert!(bob.conversation(alice_id, Some(1))?.messages.len() == 1);
    assert_encrypted(&alice_dir, b"Saved while offline")?;
    assert_encrypted(&bob_dir, b"Hello, Bob")?;
    alice.close().await;
    bob.close().await;
    Ok(())
}

async fn wait_for(mut predicate: impl FnMut() -> bool) -> anyhow::Result<()> {
    timeout(Duration::from_secs(20), async {
        while !predicate() {
            sleep(Duration::from_millis(30)).await;
        }
    })
    .await?;
    Ok(())
}

fn assert_encrypted(state: &PathBuf, text: &[u8]) -> anyhow::Result<()> {
    let history = std::fs::read(state.join("chat.enc"))?;
    assert!(!history.windows(text.len()).any(|window| window == text));
    Ok(())
}

#[tokio::test]
async fn unhosted_delivery_survives_restart_and_caches_before_receipt() -> anyhow::Result<()> {
    let temp = tempfile::tempdir()?;
    let alice_dir = temp.path().join("alice");
    let alice_key = SecretKey::generate();
    let alice_id = alice_key.public();
    let bob_dir = temp.path().join("bob");
    let bob_key = SecretKey::generate();
    let bob_id = bob_key.public();
    let alice = Chat::open(alice_dir.clone(), alice_key.clone()).await?;
    let bob = Chat::open(bob_dir.clone(), bob_key.clone()).await?;
    alice.pair(&bob.snapshot()?.invite, "Bob").await?;
    alice.close().await;
    bob.close().await;

    let alice = Chat::open(alice_dir.clone(), alice_key.clone()).await?;
    let input = temp.path().join("sample.bin");
    let bytes: Vec<u8> = (0..512 * 1024).map(|index| (index % 251) as u8).collect();
    std::fs::write(&input, &bytes)?;
    let id = alice
        .attach(bob_id, "sample.bin", tokio::fs::File::open(&input).await?)
        .await?;
    assert!(!alice.conversation(bob_id, None)?.messages[0].delivered);
    std::fs::remove_file(&input)?;
    alice.close().await;

    let bob = Chat::open(bob_dir.clone(), bob_key).await?;
    let alice = Chat::open(alice_dir.clone(), alice_key).await?;
    wait_for(|| alice.conversation(bob_id, None).unwrap().messages[0].delivered).await?;
    let message = bob.conversation(alice_id, None)?.messages.pop().unwrap();
    assert_eq!(
        timeout(Duration::from_secs(2), bob.notices().next()).await?,
        Some(Notice::Attachment)
    );
    let file = message.attachment.unwrap();
    assert_eq!(
        (file.name.as_str(), file.length),
        ("sample.bin", bytes.len() as u64)
    );
    let cache = bob_dir
        .join("chat-files/incoming")
        .join(alice_id.to_string())
        .join(format!("{id}.szw"));
    assert!(cache.is_file(), "receipt before local download finished");
    alice.close().await;
    let path = temp.path().join("saved.bin");
    bob.save_attachment(alice_id, &id, &path).await?;
    assert_eq!(std::fs::read(&path)?, bytes);
    assert!(cache.exists());
    assert!(
        !std::fs::read(&cache)?
            .windows(48)
            .any(|part| part == &bytes[..48])
    );
    assert!(bob.save_attachment(alice_id, &id, &path).await.is_err());
    assert_eq!(std::fs::read(&path)?, bytes);

    let export = temp.path().join("saved-again.bin");
    bob.save_attachment(alice_id, &id, &export).await?;
    assert_eq!(std::fs::read(export)?, bytes);
    bob.close().await;
    Ok(())
}

#[test]
fn internet_is_default_including_for_existing_profiles() -> anyhow::Result<()> {
    let state = tempfile::tempdir()?;
    let config = state.path().join("chat-network.json");
    assert!(!ChatNetwork::load(state.path())?.direct_only);
    assert!(ChatNetwork::transfer_relay(state.path(), None)?.is_some());

    std::fs::write(&config, r#"{"internet":false,"relay_url":""}"#)?;
    assert!(!ChatNetwork::load(state.path())?.direct_only);
    assert!(ChatNetwork::transfer_relay(state.path(), None)?.is_some());

    std::fs::write(&config, r#"{"direct_only":true,"relay_url":""}"#)?;
    assert!(ChatNetwork::transfer_relay(state.path(), None)?.is_none());
    assert!(ChatNetwork::transfer_relay(state.path(), Some("http://example.org/")).is_err());
    Ok(())
}

#[tokio::test]
async fn group_reaches_every_member_and_shares_one_file_snapshot() -> anyhow::Result<()> {
    let temp = tempfile::tempdir()?;
    let alice_dir = temp.path().join("alice");
    let bob_dir = temp.path().join("bob");
    let cara_dir = temp.path().join("cara");
    let (alice_key, bob_key, cara_key) = (
        SecretKey::generate(),
        SecretKey::generate(),
        SecretKey::generate(),
    );
    let (alice_id, bob_id, cara_id) = (alice_key.public(), bob_key.public(), cara_key.public());
    let alice = Chat::open(alice_dir.clone(), alice_key).await?;
    let bob = Chat::open(bob_dir, bob_key).await?;
    let cara = Chat::open(cara_dir.clone(), cara_key.clone()).await?;
    alice.pair(&bob.snapshot()?.invite, "Bob").await?;
    alice.pair(&cara.snapshot()?.invite, "Cara").await?;
    cara.close().await;

    let group = alice.create_group("Weekend", vec![bob_id, cara_id])?;
    let first = "11111111111111111111111111111111".to_owned();
    alice.send_group(&group, first.clone(), "Hello, group!".into())?;
    alice.send_group(&group, first.clone(), "Hello, group!".into())?;
    wait_for(|| {
        bob.group_conversation(&group, None)
            .is_ok_and(|thread| thread.total == 1)
    })
    .await?;
    wait_for(|| alice.group_conversation(&group, None).unwrap().messages[0].delivered_count == 1)
        .await?;
    assert_eq!(
        alice.group_conversation(&group, None)?.messages[0].recipient_count,
        2
    );

    let input = temp.path().join("plan.txt");
    let bytes = "Syzweft group attachment\n".repeat(8192);
    std::fs::write(&input, bytes.as_bytes())?;
    let file_id = alice
        .attach_group(&group, "plan.txt", tokio::fs::File::open(&input).await?)
        .await?;
    std::fs::remove_file(input)?;
    let snapshots = alice_dir
        .join("chat-files/groups")
        .join(&group)
        .join(alice_id.to_string());
    assert_eq!(std::fs::read_dir(snapshots)?.count(), 1);

    let cara = Chat::open(cara_dir, cara_key).await?;
    wait_for(|| {
        cara.group_conversation(&group, None)
            .is_ok_and(|thread| thread.total == 2)
    })
    .await?;
    wait_for(|| {
        alice
            .group_conversation(&group, None)
            .unwrap()
            .messages
            .iter()
            .any(|message| message.id == file_id && message.delivered_count == 2)
    })
    .await?;
    assert_eq!(
        cara.group_conversation(&group, None)?
            .messages
            .first()
            .unwrap()
            .text,
        "Hello, group!"
    );

    let destination_bob = temp.path().join("bob-plan.txt");
    let destination_cara = temp.path().join("cara-plan.txt");
    tokio::try_join!(
        bob.save_group_attachment(&group, alice_id, &file_id, &destination_bob),
        cara.save_group_attachment(&group, alice_id, &file_id, &destination_cara),
    )?;
    assert_eq!(std::fs::read_to_string(destination_bob)?, bytes);
    assert_eq!(std::fs::read_to_string(destination_cara)?, bytes);

    let reply = "33333333333333333333333333333333".to_owned();
    bob.send_group(&group, reply.clone(), "Reply from Bob".into())?;
    for chat in [&alice, &cara] {
        wait_for(|| {
            chat.group_conversation(&group, None)
                .unwrap()
                .messages
                .iter()
                .any(|message| message.id == reply && message.author == bob_id)
        })
        .await?;
    }
    assert!(
        cara.conversation(bob_id, None).is_err(),
        "group membership must not authorize private messages"
    );

    alice.close().await;
    bob.close().await;
    cara.close().await;
    Ok(())
}

#[tokio::test]
async fn admins_manage_groups_and_removed_members_stop_receiving() -> anyhow::Result<()> {
    let temp = tempfile::tempdir()?;
    let cara_key = SecretKey::generate();
    let cara_dir = temp.path().join("cara");
    let owner = Chat::open(temp.path().join("owner"), SecretKey::generate()).await?;
    let bob = Chat::open(temp.path().join("bob"), SecretKey::generate()).await?;
    let cara = Chat::open(cara_dir.clone(), cara_key.clone()).await?;
    let dev = Chat::open(temp.path().join("dev"), SecretKey::generate()).await?;
    let bob_id = owner.pair(&bob.snapshot()?.invite, "Bob").await?;
    let cara_id = owner.pair(&cara.snapshot()?.invite, "Cara").await?;
    let dev_id = owner.pair(&dev.snapshot()?.invite, "Dev").await?;
    let group = owner.create_group("Weekend", vec![bob_id, cara_id])?;
    for peer in [&bob, &cara] {
        wait_for(|| peer.group_details(&group).is_ok()).await?;
    }

    let old_id = "44444444444444444444444444444444";
    owner.send_group(&group, old_id.to_owned(), "Before Dev joined".into())?;
    wait_for(|| owner.group_conversation(&group, None).unwrap().messages[0].delivered_count == 2)
        .await?;

    assert!(
        cara.manage_group(
            &group,
            0,
            GroupChange::Rename {
                label: "Denied".into()
            }
        )
        .await
        .is_err()
    );
    owner
        .manage_group(
            &group,
            0,
            GroupChange::SetAdmin {
                member: bob_id,
                enabled: true,
            },
        )
        .await?;
    wait_for(|| {
        bob.group_details(&group)
            .is_ok_and(|details| details.role == GroupRole::Admin)
    })
    .await?;
    assert!(
        bob.manage_group(
            &group,
            1,
            GroupChange::SetAdmin {
                member: cara_id,
                enabled: true
            }
        )
        .await
        .is_err()
    );
    bob.manage_group(
        &group,
        1,
        GroupChange::Rename {
            label: "Weekend plans".into(),
        },
    )
    .await?;
    wait_for(|| {
        cara.group_details(&group)
            .is_ok_and(|details| details.label == "Weekend plans")
    })
    .await?;

    owner
        .manage_group(&group, 2, GroupChange::Add { member: dev_id })
        .await?;
    wait_for(|| {
        dev.group_details(&group)
            .is_ok_and(|details| details.members.len() == 4)
    })
    .await?;
    wait_for(|| {
        bob.group_details(&group)
            .is_ok_and(|details| details.revision == 3)
    })
    .await?;
    assert_eq!(dev.group_conversation(&group, None)?.total, 0);
    assert_eq!(
        owner.group_conversation(&group, None)?.messages[0].recipient_count,
        2
    );

    cara.close().await;
    bob.manage_group(&group, 3, GroupChange::Remove { member: cara_id })
        .await?;
    wait_for(|| {
        bob.group_details(&group)
            .is_ok_and(|details| details.revision == 4)
    })
    .await?;
    let post_id = "55555555555555555555555555555555";
    bob.send_group(&group, post_id.to_owned(), "After removal".into())?;

    let cara = Chat::open(cara_dir, cara_key).await?;
    wait_for(|| {
        cara.group_details(&group)
            .is_ok_and(|details| details.role == GroupRole::FormerMember)
    })
    .await?;
    assert!(!cara.group_conversation(&group, None)?.active);
    assert!(
        cara.send_group(
            &group,
            "66666666666666666666666666666666".into(),
            "Denied".into()
        )
        .is_err()
    );
    wait_for(|| {
        dev.group_conversation(&group, None)
            .unwrap()
            .messages
            .iter()
            .any(|message| message.id == post_id)
    })
    .await?;
    assert!(
        cara.group_conversation(&group, None)?
            .messages
            .iter()
            .all(|message| message.id != post_id)
    );

    dev.manage_group(&group, 4, GroupChange::Leave).await?;
    wait_for(|| {
        dev.group_details(&group)
            .is_ok_and(|details| details.role == GroupRole::FormerMember)
    })
    .await?;

    owner.close().await;
    bob.close().await;
    cara.close().await;
    dev.close().await;
    Ok(())
}

#[tokio::test]
async fn voice_notes_and_call_signals_use_their_conversation() -> anyhow::Result<()> {
    use base64::{Engine, engine::general_purpose::STANDARD};
    use syzweft::chat::{AudioFormat, CallSignal, VoiceNote};

    let temp = tempfile::tempdir()?;
    let alice = Chat::open(temp.path().join("alice"), SecretKey::generate()).await?;
    let bob = Chat::open(temp.path().join("bob"), SecretKey::generate()).await?;
    let cara = Chat::open(temp.path().join("cara"), SecretKey::generate()).await?;
    let (_, alice_id) = {
        let snapshot = serde_json::to_value(alice.snapshot()?)?;
        (
            snapshot["invite"].clone(),
            snapshot["device_id"].as_str().unwrap().parse()?,
        )
    };
    let bob_id = alice.pair(&bob.snapshot()?.invite, "Bob").await?;
    let cara_id = alice.pair(&cara.snapshot()?.invite, "Cara").await?;
    let group = alice.create_group("Media test", vec![bob_id, cara_id])?;
    for chat in [&bob, &cara] {
        wait_for(|| chat.group_details(&group).is_ok()).await?;
    }
    let bytes = STANDARD.encode(b"voice attachment fixture bytes");
    let note = VoiceNote {
        format: AudioFormat::Webm,
        duration_ms: 1200,
    };
    let direct = alice
        .apply(Action::VoiceSend {
            target: bob_id.to_string(),
            note,
            data: bytes.clone(),
        })
        .await?;
    wait_for(|| {
        bob.conversation(alice_id, None)
            .is_ok_and(|thread| thread.total == 1)
    })
    .await?;
    let got = bob
        .apply(Action::VoicePlay {
            target: alice_id.to_string(),
            author: None,
            id: direct["id"].as_str().unwrap().to_owned(),
            outgoing: false,
        })
        .await?;
    assert_eq!(got["data"], bytes);
    let shared = alice
        .apply(Action::VoiceSend {
            target: group.clone(),
            note,
            data: bytes.clone(),
        })
        .await?;
    for chat in [&bob, &cara] {
        wait_for(|| {
            chat.group_conversation(&group, None)
                .is_ok_and(|thread| thread.total == 1)
        })
        .await?;
        let got = chat
            .apply(Action::VoicePlay {
                target: group.clone(),
                author: Some(alice_id),
                id: shared["id"].as_str().unwrap().to_owned(),
                outgoing: false,
            })
            .await?;
        assert_eq!(got["data"], bytes);
    }

    let call = "aabbccddaabbccddaabbccddaabbccdd";
    assert!(
        bob.signal_call(cara_id, call, None, 0, CallSignal::Invite { video: true })
            .await
            .is_err()
    );
    bob.signal_call(
        cara_id,
        call,
        Some(group.clone()),
        0,
        CallSignal::Invite { video: true },
    )
    .await?;
    let incoming = cara.apply(Action::IncomingCall).await?;
    assert_eq!(incoming["signal"]["video"], true);
    assert_eq!(incoming["group"], group);
    assert!(
        cara.apply(Action::CallPoll)
            .await?
            .as_array()
            .is_some_and(|events| events.len() == 1)
    );
    assert!(cara.apply(Action::IncomingCall).await?.is_null());
    let missed = "77665544776655447766554477665544";
    bob.signal_call(
        cara_id,
        missed,
        Some(group.clone()),
        0,
        CallSignal::Invite { video: false },
    )
    .await?;
    assert_eq!(cara.apply(Action::IncomingCall).await?["call"], missed);
    bob.signal_call(cara_id, missed, Some(group.clone()), 0, CallSignal::Leave)
        .await?;
    assert!(cara.apply(Action::IncomingCall).await?.is_null());
    assert!(
        bob.signal_call(cara_id, call, Some(group), 1, CallSignal::Join)
            .await
            .is_err()
    );
    alice.close().await;
    bob.close().await;
    cara.close().await;
    Ok(())
}

#[tokio::test]
async fn reply_retries_after_restart_and_search_finds_the_original() -> anyhow::Result<()> {
    use syzweft::chat::MessageRef;

    let temp = tempfile::tempdir()?;
    let alice_path = temp.path().join("alice");
    let bob_path = temp.path().join("bob");
    let alice_key = SecretKey::generate();
    let bob_key = SecretKey::generate();
    let alice_id = alice_key.public();
    let bob_id = bob_key.public();
    let alice = Chat::open(alice_path.clone(), alice_key.clone()).await?;
    let bob = Chat::open(bob_path.clone(), bob_key.clone()).await?;
    let cara = Chat::open(temp.path().join("cara"), SecretKey::generate()).await?;
    let cara_id = alice.pair(&cara.snapshot()?.invite, "Cara").await?;
    alice.pair(&bob.snapshot()?.invite, "Bob").await?;
    let original = "b".repeat(32);
    bob.enqueue(alice_id, original.clone(), "The delivery window is Friday.".into())?;
    wait_for(|| alice.conversation(bob_id, None).is_ok_and(|chat| chat.total == 1)).await?;
    bob.close().await;

    let target = MessageRef { author: bob_id, id: original.clone() };
    let reply = "a".repeat(32);
    for peer in [cara_id, bob_id, bob_id] {
        let result = alice.apply(Action::Send {
            peer,
            id: reply.clone(),
            text: "Friday works.".into(),
            reply_to: Some(target.clone()),
        }).await;
        if peer == bob_id {
            result?;
        } else {
            assert!(result.is_err(), "a reply cannot quote a different chat");
        }
    }
    alice.close().await;
    let alice = Chat::open(alice_path, alice_key).await?;
    let bob = Chat::open(bob_path, bob_key).await?;
    wait_for(|| bob.conversation(alice_id, None).is_ok_and(|chat| chat.total == 2)).await?;
    let received = bob.conversation(alice_id, None)?;
    assert_eq!(received.messages[1].reply_to.as_ref(), Some(&target));
    assert_eq!(received.quotes[&format!("{bob_id}:{original}")].text, "The delivery window is Friday.");
    let found = bob.apply(Action::SearchConversation {
        target: alice_id.to_string(),
        query: "  DELIVERY WINDOW ".into(),
    }).await?;
    assert_eq!(found.as_array().unwrap().len(), 1);
    assert_eq!(found[0]["position"], 0);
    assert_eq!(found[0]["target"]["id"], original);
    assert_eq!(bob.conversation(alice_id, Some(1))?.end, 1);
    alice.close().await;
    bob.close().await;
    cara.close().await;
    Ok(())
}

#[tokio::test]
async fn group_reply_quotes_only_history_the_member_already_has() -> anyhow::Result<()> {
    use syzweft::chat::MessageRef;

    let temp = tempfile::tempdir()?;
    let alice = Chat::open(temp.path().join("alice"), SecretKey::generate()).await?;
    let bob = Chat::open(temp.path().join("bob"), SecretKey::generate()).await?;
    let cara = Chat::open(temp.path().join("cara"), SecretKey::generate()).await?;
    let dave = Chat::open(temp.path().join("dave"), SecretKey::generate()).await?;
    let alice_id = serde_json::to_value(alice.snapshot()?)?["device_id"].as_str().unwrap().parse()?;
    let bob_id = alice.pair(&bob.snapshot()?.invite, "Bob").await?;
    let cara_id = alice.pair(&cara.snapshot()?.invite, "Cara").await?;
    let dave_id = alice.pair(&dave.snapshot()?.invite, "Dave").await?;
    let group = alice.create_group("Team", vec![bob_id, cara_id])?;
    let original = "c".repeat(32);
    alice.send_group(&group, original.clone(), "Earlier private briefing".into())?;
    for member in [&bob, &cara] {
        wait_for(|| member.group_conversation(&group, None).is_ok_and(|chat| chat.total == 1)).await?;
    }
    alice.manage_group(&group, 0, GroupChange::Add { member: dave_id }).await?;
    wait_for(|| dave.group_details(&group).is_ok_and(|info| info.revision == 1)).await?;
    let reply = "d".repeat(32);
    alice.apply(Action::SendGroup {
        expected_revision: Some(1),
        group: group.clone(),
        id: reply,
        text: "That is settled.".into(),
        reply_to: Some(MessageRef { author: alice_id, id: original.clone() }),
    }).await?;
    wait_for(|| bob.group_conversation(&group, None).is_ok_and(|chat| chat.total == 2)).await?;
    wait_for(|| dave.group_conversation(&group, None).is_ok_and(|chat| chat.total == 1)).await?;
    let existing = bob.group_conversation(&group, None)?;
    assert_eq!(existing.quotes[&format!("{alice_id}:{original}")].text, "Earlier private briefing");
    let newcomer = dave.group_conversation(&group, None)?;
    assert!(newcomer.quotes.is_empty());
    assert_eq!(newcomer.messages[0].text, "That is settled.");
    let found = dave.apply(Action::SearchConversation { target: group, query: "briefing".into() }).await?;
    assert!(found.as_array().unwrap().is_empty());
    alice.close().await;
    bob.close().await;
    cara.close().await;
    dave.close().await;
    Ok(())
}

#[tokio::test]
async fn inbox_keeps_later_arrivals_unread_and_mutes_alerts_after_restart() -> anyhow::Result<()> {
    let temp = tempfile::tempdir()?;
    let alice = Chat::open(temp.path().join("alice"), SecretKey::generate()).await?;
    let bob_path = temp.path().join("bob");
    let bob_key = SecretKey::generate();
    let bob = Chat::open(bob_path.clone(), bob_key.clone()).await?;
    let alice_id = serde_json::to_value(alice.snapshot()?)?["device_id"]
        .as_str().unwrap().parse::<iroh::EndpointId>()?;
    let bob_id = alice.pair(&bob.snapshot()?.invite, "Bob").await?;
    let target = alice_id.to_string();
    let notices = bob.notices();

    alice.enqueue(bob_id, "1".repeat(32), "First".into())?;
    assert_eq!(timeout(Duration::from_secs(10), notices.next()).await?, Some(Notice::Message));
    let displayed = bob.conversation(alice_id, None)?.end;
    bob.apply(Action::SetMuted { target: target.clone(), muted: true }).await?;
    alice.enqueue(bob_id, "2".repeat(32), "Later arrival".into())?;
    wait_for(|| bob.conversation(alice_id, None).is_ok_and(|chat| chat.total == 2)).await?;
    assert!(timeout(Duration::from_millis(150), notices.next()).await.is_err());

    bob.apply(Action::MarkRead { target: target.clone(), through: displayed }).await?;
    let summary = serde_json::to_value(bob.snapshot()?)?;
    assert_eq!(summary["contacts"][0]["unread"], 1);
    assert_eq!(summary["contacts"][0]["muted"], true);
    bob.close().await;

    let bob = Chat::open(bob_path, bob_key).await?;
    let summary = serde_json::to_value(bob.snapshot()?)?;
    assert_eq!(summary["contacts"][0]["unread"], 1);
    assert_eq!(summary["contacts"][0]["muted"], true);
    bob.apply(Action::MarkRead { target: target.clone(), through: 2 }).await?;
    bob.apply(Action::SetMuted { target, muted: false }).await?;
    let summary = serde_json::to_value(bob.snapshot()?)?;
    assert_eq!(summary["contacts"][0]["unread"], 0);
    let notices = bob.notices();
    alice.enqueue(bob_id, "3".repeat(32), "Alert restored".into())?;
    assert_eq!(timeout(Duration::from_secs(10), notices.next()).await?, Some(Notice::Message));
    alice.close().await;
    bob.close().await;
    Ok(())
}

#[tokio::test]
async fn dm_edits_and_deletion_retry_after_restart_with_authored_reactions() -> anyhow::Result<()> {
    use syzweft::chat::{MessageRef, Mutation};

    let temp = tempfile::tempdir()?;
    let alice_state = temp.path().join("alice");
    let alice_key = SecretKey::generate();
    let bob_state = temp.path().join("bob");
    let bob_key = SecretKey::generate();
    let alice_id = alice_key.public();
    let bob_id = bob_key.public();
    let alice = Chat::open(alice_state.clone(), alice_key.clone()).await?;
    let bob = Chat::open(bob_state.clone(), bob_key.clone()).await?;
    alice.pair(&bob.snapshot()?.invite, "Bob").await?;
    let id = "e".repeat(32);
    let reference = MessageRef { author: alice_id, id: id.clone() };
    alice.enqueue(bob_id, id.clone(), "Original draft".into())?;
    wait_for(|| bob.conversation(alice_id, None).is_ok_and(|thread| thread.total == 1)).await?;
    let as_bob = |change| Action::MutateMessage {
        target: alice_id.to_string(), message: reference.clone(), change,
    };
    assert!(bob.apply(as_bob(Mutation::Delete)).await.is_err());
    bob.apply(as_bob(Mutation::React { emoji: Some("👍".into()) })).await?;
    let has_reaction = || serde_json::to_value(alice.conversation(bob_id, None).unwrap()).unwrap()
        ["messages"][0]["marks"]["reactions"][bob_id.to_string()]["emoji"] == "👍";
    wait_for(has_reaction).await?;
    bob.apply(as_bob(Mutation::React { emoji: None })).await?;
    wait_for(|| !has_reaction()).await?;
    bob.close().await;

    let as_alice = |change| Action::MutateMessage {
        target: bob_id.to_string(), message: reference.clone(), change,
    };
    alice.apply(as_alice(Mutation::Edit { text: "Changed draft".into() })).await?;
    alice.apply(as_alice(Mutation::Edit { text: "Final wording".into() })).await?;
    alice.close().await;
    let alice = Chat::open(alice_state, alice_key).await?;
    let bob = Chat::open(bob_state, bob_key).await?;
    wait_for(|| bob.conversation(alice_id, None).is_ok_and(|thread| thread.messages[0].text == "Final wording")).await?;
    alice.apply(as_alice(Mutation::Delete)).await?;
    wait_for(|| bob.conversation(alice_id, None).is_ok_and(|thread| thread.messages[0].text == "Message deleted")).await?;
    let search = bob.apply(Action::SearchConversation { target: alice_id.to_string(), query: "wording".into() }).await?;
    assert!(search.as_array().unwrap().is_empty());
    assert!(alice.apply(as_alice(Mutation::Edit { text: "Cannot resurrect".into() })).await.is_err());
    alice.close().await;
    bob.close().await;
    Ok(())
}

#[tokio::test]
async fn group_changes_sync_to_the_original_audience() -> anyhow::Result<()> {
    use syzweft::chat::{MessageRef, Mutation};

    let temp = tempfile::tempdir()?;
    let key = SecretKey::generate();
    let alice_id = key.public();
    let alice = Chat::open(temp.path().join("alice"), key).await?;
    let key = SecretKey::generate();
    let bob_id = key.public();
    let bob = Chat::open(temp.path().join("bob"), key).await?;
    let cara = Chat::open(temp.path().join("cara"), SecretKey::generate()).await?;
    let dave = Chat::open(temp.path().join("dave"), SecretKey::generate()).await?;
    alice.pair(&bob.snapshot()?.invite, "Bob").await?;
    let cara_id = alice.pair(&cara.snapshot()?.invite, "Cara").await?;
    let dave_id = alice.pair(&dave.snapshot()?.invite, "Dave").await?;
    let group = alice.create_group("Group changes", vec![bob_id, cara_id])?;
    let reference = MessageRef { author: alice_id, id: "f".repeat(32) };
    alice.send_group(&group, reference.id.clone(), "Early version".into())?;
    for member in [&bob, &cara] {
        wait_for(|| member.group_conversation(&group, None).is_ok_and(|thread| thread.total == 1)).await?;
    }
    alice.manage_group(&group, 0, GroupChange::Add { member: dave_id }).await?;
    for member in [&bob, &cara, &dave] {
        wait_for(|| member.group_details(&group).is_ok_and(|details| details.revision == 1)).await?;
    }
    let change = |change| Action::MutateMessage { target: group.clone(), message: reference.clone(), change };
    bob.apply(change(Mutation::React { emoji: Some("❤️".into()) })).await?;
    wait_for(|| serde_json::to_value(cara.group_conversation(&group, None).unwrap()).unwrap()
        ["messages"][0]["marks"]["reactions"][bob_id.to_string()]["emoji"] == "❤️").await?;
    alice.apply(change(Mutation::Edit { text: "Edited wording".into() })).await?;
    for member in [&bob, &cara] {
        wait_for(|| member.group_conversation(&group, None).is_ok_and(|thread| thread.messages[0].text == "Edited wording")).await?;
    }
    alice.apply(change(Mutation::Delete)).await?;
    for member in [&bob, &cara] {
        wait_for(|| member.group_conversation(&group, None).is_ok_and(|thread| thread.messages[0].text == "Message deleted")).await?;
    }
    assert_eq!(dave.group_conversation(&group, None)?.total, 0);
    for member in [alice, bob, cara, dave] { member.close().await; }
    Ok(())
}

#[tokio::test]
async fn chat_activity_is_opt_in_and_read_queue_survives_restart() -> anyhow::Result<()> {
    use syzweft::chat::ChatPrivacy;

    let temp = tempfile::tempdir()?;
    let alice_path = temp.path().join("alice");
    let bob_path = temp.path().join("bob");
    let alice_key = SecretKey::generate();
    let bob_key = SecretKey::generate();
    let alice_id = alice_key.public();
    let alice = Chat::open(alice_path.clone(), alice_key.clone()).await?;
    let bob = Chat::open(bob_path.clone(), bob_key.clone()).await?;
    let bob_id = alice.pair(&bob.snapshot()?.invite, "Bob").await?;
    let both = || Action::SetPrivacy { privacy: ChatPrivacy { typing: true, receipts: true } };
    let off = || Action::SetPrivacy { privacy: ChatPrivacy::default() };
    let mark = |through| Action::MarkRead { target: alice_id.to_string(), through };
    let bob_typing = || Action::Typing { target: alice_id.to_string() };
    let receipt = |chat: &Chat, index: usize| -> bool {
        let wire = serde_json::to_value(chat.conversation(bob_id, None).unwrap()).unwrap();
        wire["messages"][index]["marks"]["read_by"] == serde_json::json!([bob_id])
    };

    alice.apply(both()).await?;
    bob.apply(bob_typing()).await?;
    alice.enqueue(bob_id, "1".repeat(32), "Read privately".into())?;
    wait_for(|| bob.conversation(alice_id, None).unwrap().total == 1).await?;
    bob.apply(mark(1)).await?;
    assert!(alice.conversation(bob_id, None)?.typing.is_empty());
    assert!(!receipt(&alice, 0usize));
    bob.apply(both()).await?;
    bob.apply(bob_typing()).await?;
    wait_for(|| alice.conversation(bob_id, None).is_ok_and(|thread| thread.typing == ["Bob"])).await?;

    alice.enqueue(bob_id, "2".repeat(32), "Read while sender is away".into())?;
    wait_for(|| alice.conversation(bob_id, None).unwrap().messages[1].delivered).await?;
    alice.close().await;
    bob.apply(mark(2)).await?;
    bob.close().await;
    let bob = Chat::open(bob_path, bob_key).await?;
    assert_eq!(serde_json::to_value(bob.snapshot()?)?["privacy"]["receipts"], true);
    let alice = Chat::open(alice_path.clone(), alice_key.clone()).await?;
    bob.apply(Action::NetworkChanged).await?;
    wait_for(|| receipt(&alice, 1usize)).await?;
    assert!(!receipt(&alice, 0usize));
    assert!(alice.conversation(bob_id, None)?.typing.is_empty());

    alice.enqueue(bob_id, "3".repeat(32), "Read before disabling receipts".into())?;
    wait_for(|| alice.conversation(bob_id, None).unwrap().messages[2].delivered).await?;
    alice.close().await;
    bob.apply(mark(3)).await?;
    bob.apply(off()).await?;
    bob.apply(both()).await?;
    let alice = Chat::open(alice_path, alice_key).await?;
    bob.apply(Action::NetworkChanged).await?;
    bob.apply(bob_typing()).await?;
    wait_for(|| alice.conversation(bob_id, None).is_ok_and(|thread| !thread.typing.is_empty())).await?;
    wait_for(|| alice.conversation(bob_id, None).is_ok_and(|thread| thread.typing.is_empty())).await?;
    assert!(!receipt(&alice, 2usize));
    alice.close().await;
    bob.close().await;
    Ok(())
}

#[tokio::test]
async fn group_activity_respects_individual_privacy() -> anyhow::Result<()> {
    use syzweft::chat::ChatPrivacy;

    let temp = tempfile::tempdir()?;
    let alice = Chat::open(temp.path().join("alice"), SecretKey::generate()).await?;
    let bob = Chat::open(temp.path().join("bob"), SecretKey::generate()).await?;
    let cara = Chat::open(temp.path().join("cara"), SecretKey::generate()).await?;
    let bob_id = alice.pair(&bob.snapshot()?.invite, "Bob").await?;
    let cara_id = alice.pair(&cara.snapshot()?.invite, "Cara").await?;
    let both = || Action::SetPrivacy { privacy: ChatPrivacy { typing: true, receipts: true } };
    alice.apply(both()).await?;
    bob.apply(both()).await?;
    let group = alice.create_group("Group activity", vec![bob_id, cara_id])?;
    alice.send_group(&group, "a".repeat(32), "Group message".into())?;
    for member in [&bob, &cara] {
        wait_for(|| member.group_conversation(&group, None).is_ok_and(|thread| thread.total == 1)).await?;
    }
    let mark = || Action::MarkRead { target: group.clone(), through: 1 };
    cara.apply(mark()).await?;
    cara.apply(Action::Typing { target: group.clone() }).await?;
    bob.apply(mark()).await?;
    bob.apply(Action::Typing { target: group.clone() }).await?;
    let state = || serde_json::to_value(alice.group_conversation(&group, None).unwrap()).unwrap();
    wait_for(|| state()["messages"][0]["marks"]["read_by"] == serde_json::json!([bob_id])).await?;
    wait_for(|| state()["typing"] == serde_json::json!(["Bob"])).await?;
    assert!(cara.group_conversation(&group, None)?.typing.is_empty());
    assert!(serde_json::to_value(bob.group_conversation(&group, None)?)?
        ["messages"][0]["marks"]["read_by"].is_null());
    for member in [alice, bob, cara] { member.close().await; }
    Ok(())
}

#[tokio::test]
async fn self_chat_profile_sync_blocking_reporting_and_message_cancel() -> anyhow::Result<()> {
    let temp = tempfile::tempdir()?;
    let alice_dir = temp.path().join("alice");
    let bob_dir = temp.path().join("bob");
    let alice = Chat::open(alice_dir.clone(), SecretKey::generate()).await?;
    let bob = Chat::open(bob_dir.clone(), SecretKey::generate()).await?;
    let alice_id = serde_json::to_value(alice.snapshot()?)?["device_id"]
        .as_str()
        .unwrap()
        .parse::<iroh::EndpointId>()?;

    // Self profile & self contact ("You")
    let tiny_png = "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=";
    alice
        .apply(Action::SetProfile {
            name: "Alice".into(),
            bio: "P2P builder".into(),
            handle: "alice".into(),
            avatar: Some(tiny_png.into()),
        })
        .await?;
    alice
        .apply(Action::Send {
            peer: alice_id,
            id: "a".repeat(32),
            text: "Note to myself".into(),
            reply_to: None,
        })
        .await?;
    let self_file = temp.path().join("note.txt");
    std::fs::write(&self_file, b"self attachment body")?;
    let self_att_id = alice
        .attach(alice_id, "note.txt", tokio::fs::File::open(&self_file).await?)
        .await?;
    let exported_self = temp.path().join("exported-note.txt");
    alice
        .save_attachment(alice_id, &self_att_id, &exported_self)
        .await?;
    assert_eq!(std::fs::read(exported_self)?, b"self attachment body");
    let snap = serde_json::to_value(alice.snapshot()?)?;
    assert_eq!(snap["profile"]["name"], "Alice");
    assert_eq!(snap["profile"]["handle"], "@alice");
    assert_eq!(snap["self_chat"]["is_self"], true);
    assert_eq!(snap["self_chat"]["label"], "Alice (You)");
    assert_eq!(alice.conversation(alice_id, None)?.total, 2);

    // Pair with Bob -> Bob automatically receives Alice's profile
    let bob_id = alice.pair(&bob.snapshot()?.invite, "").await?;
    wait_for(|| {
        let snap = serde_json::to_value(bob.snapshot().unwrap()).unwrap();
        snap["contacts"].as_array().unwrap().first().is_some_and(|c| c["remote_name"] == "Alice")
    })
    .await?;
    let bob_snap = serde_json::to_value(bob.snapshot()?)?;
    assert_eq!(bob_snap["contacts"][0]["label"], "Alice");
    assert_eq!(bob_snap["contacts"][0]["bio"], "P2P builder");
    assert_eq!(bob_snap["contacts"][0]["avatar"], tiny_png);

    // Cancel queued message before delivery while Bob is closed
    bob.close().await;
    let queued_id = "b".repeat(32);
    alice.enqueue(bob_id, queued_id.clone(), "Never send this".into())?;
    assert_eq!(alice.conversation(bob_id, None)?.total, 1);
    alice
        .apply(Action::CancelMessage {
            target: bob_id.to_string(),
            id: queued_id,
        })
        .await?;
    assert_eq!(alice.conversation(bob_id, None)?.total, 0);

    // Block contact and report + delete
    let stay_id = "c".repeat(32);
    alice.enqueue(bob_id, stay_id.clone(), "Sent then deleted locally".into())?;
    alice
        .apply(Action::DeleteLocalMessage {
            target: bob_id.to_string(),
            id: stay_id,
            author: None,
        })
        .await?;
    assert_eq!(alice.conversation(bob_id, None)?.total, 0);

    alice
        .apply(Action::SetBlocked {
            peer: bob_id,
            blocked: true,
        })
        .await?;
    assert!(alice.enqueue(bob_id, "d".repeat(32), "blocked".into()).is_err());
    alice
        .apply(Action::ReportContact {
            target: bob_id.to_string(),
            reason: "Spam".into(),
            note: "Unsolicited test".into(),
            block_and_delete: true,
        })
        .await?;
    let after = serde_json::to_value(alice.snapshot()?)?;
    assert!(after["contacts"].as_array().unwrap().is_empty());
    assert_eq!(after["blocked_contacts"].as_array().unwrap().len(), 1);
    assert_eq!(after["reports_count"], 1);

    alice.close().await;
    Ok(())
}

#[tokio::test]
async fn media_reopens_from_disk_after_sender_and_receiver_exit() -> anyhow::Result<()> {
    use base64::{Engine, engine::general_purpose::STANDARD};
    use serde_json::json;
    let temp = tempfile::tempdir()?;
    let dir = temp.path().join("recipient");
    let key = SecretKey::generate();
    let sender_key = SecretKey::generate();
    let from = sender_key.public();
    let to = key.public();
    let sender = Chat::open(temp.path().join("sender"), sender_key.clone()).await?;
    let recipient = Chat::open(dir.clone(), key.clone()).await?;
    sender.pair(&recipient.snapshot()?.invite, "Local media test").await?;
    let source = temp.path().join("media");
    let bytes = b"verified media fixture".repeat(25000);
    std::fs::write(&source, &bytes)?;
    let mut poster = vec![0xff, 0xd8, 0xff];
    poster.extend_from_slice(b"private thumbnail fixture");
    let jpeg = STANDARD.encode(&poster);
    let mut requests = vec![];
    for name in ["local.jpg", "local.mp4"] {
        let id = sender.attach(to, name, tokio::fs::File::open(&source).await?).await?;
        wait_for(|| recipient.conversation(from, None).unwrap().messages.iter().any(|m| m.id == id)).await?;
        let mut media = json!({"target":from, "id":id, "outgoing":false, "local_only":true});
        let scratch = || -> std::io::Result<tokio::fs::File> {
            Ok(tokio::fs::File::from_std(tempfile::tempfile()?))
        };
        wait_for(||sender.conversation(to,None).unwrap().messages.iter().any(|m|m.id==id && m.delivered)).await?;
        recipient.media_preview(serde_json::from_value(media.clone())?, scratch()?).await?;
        let cache = dir.join("chat-files/incoming").join(from.to_string()).join(format!("{id}.szw"));
        assert!(cache.is_file(), "unhosted media should be local on delivery");
        media["local_only"] = false.into();
        let preview = temp.path().join(name);
        let out = tokio::fs::File::create(&preview).await?;
        let first = recipient.media_preview(serde_json::from_value(media.clone())?, out);
        let second = recipient.media_preview(serde_json::from_value(media.clone())?, scratch()?);
        let (a, b) = tokio::try_join!(first, second)?;
        assert_eq!(a, b);
        assert_eq!(std::fs::read(preview)?, bytes);
        assert!(cache.is_file());
        media["local_only"] = true.into();
        recipient.apply(serde_json::from_value(json!({"action":"media_poster",
            "media":media, "data":jpeg, "duration_ms":1250}))?).await?;
        requests.push(media);
    }
    sender.close().await;
    recipient.close().await;
    std::fs::remove_file(source)?;
    let posters = dir.join("media-posters");
    assert_eq!(std::fs::read_dir(&posters)?.count(), 2);
    for entry in std::fs::read_dir(&posters)? {
        assert!(!std::fs::read(entry?.path())?.windows(poster.len()).any(|chunk| chunk == poster));
    }
    // Neither user has the original input or a live peer. Seek backwards,
    // cross age and receiver record boundaries and read the final short block.
    let check_ranges = |reader: syzweft::chat::MediaReader| -> anyhow::Result<()> {
        let mut block = vec![0; 68000];
        for offset in [bytes.len() - 11, 131069, 65529, 0, 393213, 4, bytes.len()] {
            let n = reader.read_at(offset as u64, &mut block)?;
            assert_eq!(n, block.len().min(bytes.len() - offset));
            assert_eq!(&block[..n], &bytes[offset..offset + n]);
        }
        Ok(())
    };
    let sender = Chat::open(temp.path().join("sender"), sender_key).await?;
    for media in &requests {
        let sent = json!({"target":to, "id":media["id"], "outgoing":true, "local_only":true});
        check_ranges(sender.open_media(serde_json::from_value(sent)?).await?)?;
    }
    sender.close().await;
    let restarted = Chat::open(dir.clone(), key).await?;
    for media in &requests {
        check_ranges(restarted.open_media(serde_json::from_value(media.clone())?).await?)?;
        let read = json!({"action":"media_poster","media":media});
        let saved = restarted.apply(serde_json::from_value(read.clone())?).await?;
        assert_eq!(saved["data"], jpeg);
        assert_eq!(saved["duration_ms"], 1250);
        let output = temp.path().join("reopened");
        restarted.media_preview(serde_json::from_value(media.clone())?, tokio::fs::File::create(&output).await?).await?;
        assert_eq!(std::fs::read(output)?, bytes);
    }
    for entry in std::fs::read_dir(posters)? {
        std::fs::write(entry?.path(), [0; 90])?;
    }
    let read = json!({"action":"media_poster","media":requests[0]});
    assert!(restarted.apply(serde_json::from_value(read)?).await?.is_null());
    // A damaged middle record must never be served even on repeated reads.
    let path = dir.join("chat-files/incoming").join(from.to_string())
        .join(format!("{}.szw", requests[1]["id"].as_str().unwrap()));
    let mut damaged = std::fs::read(&path)?;
    damaged[160000] ^= 1;
    std::fs::write(path, damaged)?;
    let reader = restarted.open_media(serde_json::from_value(requests[1].clone())?).await?;
    let mut buf = [0; 12];
    assert_eq!(reader.read_at(0, &mut buf)?, 12);
    for _ in 0..2 {
        assert!(reader.read_at(160000, &mut buf).is_err());
    }
    assert_eq!(reader.read_at(0, &mut buf)?, 12);
    assert_eq!(&buf, &bytes[..12]);
    restarted.close().await;
    Ok(())
}
