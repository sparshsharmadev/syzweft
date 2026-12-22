package dev.syzweft.signingtest;

import android.content.Context;

final class NativeTransfer {
    interface InviteListener {
        void onInvite(String inviteJson);
    }

    static {
        System.loadLibrary("syzweft");
    }

    static native void initialize(Context context);
    static native String chatNetwork(String state);
    static native String chatDesktop(String state, String command);
    static native String chatAccount(String state, String request);
    static native byte[] chatSessionKey();
    static native void chatResume(String state, byte[] key, boolean callsOnly);
    static native void chatEndCallSession();
    static native String chatStart(String state, String passphrase, boolean directOnly, String relayUrl);
    static native String chatAction(String request);
    static native String scanInvite(byte[] preview, int width, int height, boolean moving);
    static native void chatMoveReceive(String state, String passphrase, String job,
                                       boolean directOnly, String relayUrl, InviteListener listener);
    static native void chatMoveCancel(String job);
    static native void chatBackup(String state, String passphrase, int descriptor, boolean restore);
    static native void chatMoveSend(String state, String passphrase, String invite);
    static native void chatMailboxStart(String state, byte[] seed);
    static native String chatMailboxPoll(String dismiss, boolean networkChanged);
    static native void chatBackground();
    static native void chatLock();
    static native String chatWaitNotice();
    static native void chatRegisterPush(String token);
    static native String chatPushPreview(String state, byte[] key, String token, String source);
    static native String chatPushEvent(String token, String inbox, String sender, byte[] packet);
    static native void chatReceiverIdle();
    static native void chatScreenIdle(boolean idle);
    static native void chatAttach(String peer, String name, int descriptor);
    static native void chatMediaPreview(String request, int descriptor);
    static native long chatMediaOpen(String request, long length);
    static native int chatMediaRead(long handle, long position, byte[] data, int offset, int size);
    static native void chatMediaClose(long handle);
    static native void chatExport(String peer, String author, String id, int descriptor);
    static native String deviceId(String state, String passphrase);
    static native void send(String state, String passphrase, String receiver, byte[] invitation,
                            String relayUrl, boolean hardwareProof, int descriptor, HardwareSigner signer);
    static native void receive(String state, String passphrase, String sender, String relayUrl,
                               byte[] approverDer, String outputPath, String receivePassphrase,
                               InviteListener listener);
    static native long exportFile(String inputPath, int outDescriptor, String receivePassphrase);
    static native String queueFile(String state, String receiver, String fileName, int descriptor,
                                   String outboxPassphrase);
    static native String listOutbox(String state);
    static native void retryJob(String state, String passphrase, String jobId, byte[] invitation,
                                String outboxPassphrase, String relayUrl, boolean hardwareProof,
                                HardwareSigner signer);

    private NativeTransfer() {}
}
