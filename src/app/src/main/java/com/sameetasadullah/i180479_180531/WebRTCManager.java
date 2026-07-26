package com.turkhackteam.org;

import android.content.Context;
import android.util.Log;

import androidx.annotation.NonNull;

import com.google.firebase.database.DataSnapshot;
import com.google.firebase.database.DatabaseError;
import com.google.firebase.database.DatabaseReference;
import com.google.firebase.database.FirebaseDatabase;
import com.google.firebase.database.ValueEventListener;

import org.webrtc.AudioSource;
import org.webrtc.AudioTrack;
import org.webrtc.IceCandidate;
import org.webrtc.MediaConstraints;
import org.webrtc.MediaStream;
import org.webrtc.PeerConnection;
import org.webrtc.PeerConnectionFactory;
import org.webrtc.RtpReceiver;
import org.webrtc.SdpObserver;
import org.webrtc.SessionDescription;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public class WebRTCManager {
    private static final String TAG = "WebRTCManager";

    private static final List<PeerConnection.IceServer> ICE_SERVERS = new ArrayList<PeerConnection.IceServer>() {{
        add(PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer());
        add(PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer());
        add(PeerConnection.IceServer.builder("stun:stun2.l.google.com:19302").createIceServer());
        add(PeerConnection.IceServer.builder("stun:stun.relay.metered.ca:80").createIceServer());
    }};

    private Context context;
    private PeerConnectionFactory peerConnectionFactory;
    private PeerConnection peerConnection;
    private AudioSource audioSource;
    private AudioTrack localAudioTrack;
    private DatabaseReference callsRef;
    private String callId;
    private boolean isCaller;
    private CallStateListener listener;
    private boolean released = false;

    public WebRTCManager(Context context, CallStateListener listener) {
        this.context = context;
        this.listener = listener;
        this.callsRef = FirebaseDatabase.getInstance().getReference("Calls");
        initializePeerConnectionFactory();
    }

    private void initializePeerConnectionFactory() {
        try {
            PeerConnectionFactory.InitializationOptions options =
                    PeerConnectionFactory.InitializationOptions.builder(context)
                            .setEnableInternalTracer(false)
                            .createInitializationOptions();
            PeerConnectionFactory.initialize(options);

            PeerConnectionFactory.Options factoryOptions = new PeerConnectionFactory.Options();
            peerConnectionFactory = PeerConnectionFactory.builder()
                    .setOptions(factoryOptions)
                    .createPeerConnectionFactory();
        } catch (Exception e) {
            Log.e(TAG, "PeerConnectionFactory init failed: " + e.getMessage());
        }
    }

    public String startCall(String callerId, String calleeId) {
        isCaller = true;
        callId = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        setupPeerConnection();
        if (peerConnection == null) return callId;
        createAudioTrack();

        Map<String, Object> callData = new HashMap<>();
        callData.put("callerId", callerId);
        callData.put("calleeId", calleeId);
        callData.put("status", "calling");
        callData.put("callId", callId);
        callsRef.child(callId).setValue(callData);

        createOffer();
        listenForAnswer();
        return callId;
    }

    public void answerCall(String callId) {
        if (callId == null) return;
        this.callId = callId;
        this.isCaller = false;
        setupPeerConnection();
        if (peerConnection == null) return;
        createAudioTrack();

        callsRef.child(callId).child("offer").addListenerForSingleValueEvent(new ValueEventListener() {
            @Override
            public void onDataChange(@NonNull DataSnapshot snapshot) {
                if (snapshot.exists()) {
                    String sdp = snapshot.child("sdp").getValue(String.class);
                    String type = snapshot.child("type").getValue(String.class);
                    if (sdp != null && type != null && peerConnection != null) {
                        SessionDescription remoteSdp = new SessionDescription(
                                SessionDescription.Type.fromCanonicalForm(type), sdp);
                        peerConnection.setRemoteDescription(new SimpleSdpObserver() {
                            @Override
                            public void onSetSuccess() {
                                createAnswer();
                            }
                        }, remoteSdp);
                    }
                }
            }
            @Override
            public void onCancelled(@NonNull DatabaseError error) {}
        });

        listenForIceCandidates();
        callsRef.child(callId).child("status").setValue("accepted");
    }

    private void setupPeerConnection() {
        if (peerConnectionFactory == null) return;
        PeerConnection.RTCConfiguration config = new PeerConnection.RTCConfiguration(ICE_SERVERS);
        config.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN;
        config.continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY;

        peerConnection = peerConnectionFactory.createPeerConnection(config, new PeerConnection.Observer() {
            @Override
            public void onSignalingChange(PeerConnection.SignalingState state) {}

            @Override
            public void onIceConnectionChange(PeerConnection.IceConnectionState state) {
                Log.d(TAG, "ICE state: " + state);
                if (state == PeerConnection.IceConnectionState.CONNECTED
                        || state == PeerConnection.IceConnectionState.COMPLETED) {
                    if (listener != null) listener.onCallConnected();
                } else if (state == PeerConnection.IceConnectionState.DISCONNECTED
                        || state == PeerConnection.IceConnectionState.FAILED
                        || state == PeerConnection.IceConnectionState.CLOSED) {
                    if (!released && listener != null) listener.onCallEnded();
                }
            }

            @Override public void onIceConnectionReceivingChange(boolean b) {}
            @Override public void onIceGatheringChange(PeerConnection.IceGatheringState state) {}

            @Override
            public void onIceCandidate(IceCandidate candidate) {
                if (callId == null) return;
                Map<String, Object> candidateMap = new HashMap<>();
                candidateMap.put("sdp", candidate.sdp);
                candidateMap.put("sdpMid", candidate.sdpMid);
                candidateMap.put("sdpMLineIndex", candidate.sdpMLineIndex);
                String path = isCaller ? "callerCandidates" : "calleeCandidates";
                callsRef.child(callId).child(path).push().setValue(candidateMap);
            }

            @Override public void onIceCandidatesRemoved(IceCandidate[] candidates) {}
            @Override public void onAddStream(MediaStream stream) {}
            @Override public void onRemoveStream(MediaStream stream) {}
            @Override public void onDataChannel(org.webrtc.DataChannel channel) {}
            @Override public void onRenegotiationNeeded() {}
            @Override public void onAddTrack(RtpReceiver receiver, MediaStream[] streams) {}
        });

        if (peerConnection == null) {
            Log.e(TAG, "createPeerConnection returned null");
        }
    }

    private void createAudioTrack() {
        if (peerConnectionFactory == null || peerConnection == null) return;
        try {
            MediaConstraints audioConstraints = new MediaConstraints();
            audioConstraints.mandatory.add(new MediaConstraints.KeyValuePair("echoCancellation", "true"));
            audioConstraints.mandatory.add(new MediaConstraints.KeyValuePair("noiseSuppression", "true"));

            audioSource = peerConnectionFactory.createAudioSource(audioConstraints);
            localAudioTrack = peerConnectionFactory.createAudioTrack("ARDAMSa0", audioSource);
            localAudioTrack.setEnabled(true);
            peerConnection.addTrack(localAudioTrack);
        } catch (Exception e) {
            Log.e(TAG, "createAudioTrack error: " + e.getMessage());
        }
    }

    private void createOffer() {
        if (peerConnection == null) return;
        MediaConstraints sdpConstraints = new MediaConstraints();
        sdpConstraints.mandatory.add(new MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"));
        sdpConstraints.mandatory.add(new MediaConstraints.KeyValuePair("OfferToReceiveVideo", "false"));

        peerConnection.createOffer(new SimpleSdpObserver() {
            @Override
            public void onCreateSuccess(SessionDescription sdp) {
                if (peerConnection == null) return;
                peerConnection.setLocalDescription(new SimpleSdpObserver(), sdp);
                Map<String, String> offerMap = new HashMap<>();
                offerMap.put("sdp", sdp.description);
                offerMap.put("type", sdp.type.canonicalForm());
                if (callId != null) {
                    callsRef.child(callId).child("offer").setValue(offerMap);
                    listenForIceCandidates();
                }
            }
        }, sdpConstraints);
    }

    private void createAnswer() {
        if (peerConnection == null) return;
        MediaConstraints sdpConstraints = new MediaConstraints();
        sdpConstraints.mandatory.add(new MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"));
        sdpConstraints.mandatory.add(new MediaConstraints.KeyValuePair("OfferToReceiveVideo", "false"));

        peerConnection.createAnswer(new SimpleSdpObserver() {
            @Override
            public void onCreateSuccess(SessionDescription sdp) {
                if (peerConnection == null) return;
                peerConnection.setLocalDescription(new SimpleSdpObserver(), sdp);
                Map<String, String> answerMap = new HashMap<>();
                answerMap.put("sdp", sdp.description);
                answerMap.put("type", sdp.type.canonicalForm());
                if (callId != null) {
                    callsRef.child(callId).child("answer").setValue(answerMap);
                }
            }
        }, sdpConstraints);
    }

    private void listenForAnswer() {
        if (callId == null) return;
        callsRef.child(callId).child("answer").addValueEventListener(new ValueEventListener() {
            @Override
            public void onDataChange(@NonNull DataSnapshot snapshot) {
                if (snapshot.exists() && peerConnection != null
                        && peerConnection.getRemoteDescription() == null) {
                    String sdp = snapshot.child("sdp").getValue(String.class);
                    String type = snapshot.child("type").getValue(String.class);
                    if (sdp != null && type != null) {
                        SessionDescription remoteSdp = new SessionDescription(
                                SessionDescription.Type.fromCanonicalForm(type), sdp);
                        peerConnection.setRemoteDescription(new SimpleSdpObserver(), remoteSdp);
                    }
                }
            }
            @Override
            public void onCancelled(@NonNull DatabaseError error) {}
        });
    }

    private void listenForIceCandidates() {
        if (callId == null) return;
        String remotePath = isCaller ? "calleeCandidates" : "callerCandidates";
        callsRef.child(callId).child(remotePath).addValueEventListener(new ValueEventListener() {
            @Override
            public void onDataChange(@NonNull DataSnapshot snapshot) {
                for (DataSnapshot candidateSnap : snapshot.getChildren()) {
                    try {
                        String sdp = candidateSnap.child("sdp").getValue(String.class);
                        String sdpMid = candidateSnap.child("sdpMid").getValue(String.class);
                        Integer sdpMLineIndex = candidateSnap.child("sdpMLineIndex").getValue(Integer.class);
                        if (sdp != null && sdpMid != null && sdpMLineIndex != null && peerConnection != null) {
                            IceCandidate candidate = new IceCandidate(sdpMid, sdpMLineIndex, sdp);
                            peerConnection.addIceCandidate(candidate);
                        }
                    } catch (Exception e) {
                        Log.e(TAG, "Error adding ICE candidate: " + e.getMessage());
                    }
                }
            }
            @Override
            public void onCancelled(@NonNull DatabaseError error) {}
        });
    }

    public void endCall() {
        if (callId != null) {
            callsRef.child(callId).child("status").setValue("ended");
        }
        released = true;
        cleanup();
        if (listener != null) listener.onCallEnded();
    }

    public void rejectCall(String callId) {
        if (callId != null) callsRef.child(callId).child("status").setValue("rejected");
        released = true;
        cleanup();
    }

    public void listenForCallStatus(String callId, CallStateListener statusListener) {
        if (callId == null) return;
        callsRef.child(callId).child("status").addValueEventListener(new ValueEventListener() {
            @Override
            public void onDataChange(@NonNull DataSnapshot snapshot) {
                String status = snapshot.getValue(String.class);
                if (status == null || released) return;
                switch (status) {
                    case "accepted": if (statusListener != null) statusListener.onCallConnected(); break;
                    case "rejected": if (statusListener != null) statusListener.onCallRejected(); break;
                    case "ended":    if (statusListener != null) statusListener.onCallEnded();    break;
                }
            }
            @Override
            public void onCancelled(@NonNull DatabaseError error) {}
        });
    }

    public void setMicEnabled(boolean enabled) {
        if (localAudioTrack != null) localAudioTrack.setEnabled(enabled);
    }

    private void cleanup() {
        try {
            if (localAudioTrack != null) { localAudioTrack.dispose(); localAudioTrack = null; }
            if (audioSource != null) { audioSource.dispose(); audioSource = null; }
            if (peerConnection != null) { peerConnection.close(); peerConnection = null; }
        } catch (Exception e) {
            Log.e(TAG, "cleanup error: " + e.getMessage());
        }
    }

    public void release() {
        released = true;
        cleanup();
        try {
            if (peerConnectionFactory != null) { peerConnectionFactory.dispose(); peerConnectionFactory = null; }
        } catch (Exception e) {
            Log.e(TAG, "release error: " + e.getMessage());
        }
    }

    private static class SimpleSdpObserver implements SdpObserver {
        @Override public void onCreateSuccess(SessionDescription sdp) {}
        @Override public void onSetSuccess() {}
        @Override public void onCreateFailure(String s) { Log.e(TAG, "SDP create failure: " + s); }
        @Override public void onSetFailure(String s) { Log.e(TAG, "SDP set failure: " + s); }
    }

    public interface CallStateListener {
        void onCallConnected();
        void onCallEnded();
        default void onCallRejected() {}
    }
}
