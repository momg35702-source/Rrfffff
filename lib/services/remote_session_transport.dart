import 'dart:async';
import 'dart:convert';

import 'package:flutter/services.dart';
import 'package:flutter_background/flutter_background.dart';
import 'package:flutter_webrtc/flutter_webrtc.dart';

import 'native_bridge.dart';
import 'session_coordinator.dart';

/// Consent-gated WebRTC transport. Firebase is signaling/control-plane only.
/// The host is the offerer so its MediaProjection video track is negotiated
/// before the requester answers. Audio is negotiated in both directions.
class RemoteSessionTransport {
  RemoteSessionTransport({SessionCoordinator? coordinator})
      : _coordinator = coordinator ?? SessionCoordinator();

  final SessionCoordinator _coordinator;
  final RTCVideoRenderer remoteRenderer = RTCVideoRenderer();
  RTCPeerConnection? _peer;
  RTCDataChannel? _input;
  MediaStream? _screenStream;
  MediaStream? _localAudio;
  StreamSubscription? _descriptionSubscription;
  StreamSubscription? _candidateSubscription;
  StreamSubscription? _sessionSubscription;
  Timer? _expiryTimer;
  Timer? _clipboardTimer;
  String? _sessionId;
  String? _localUid;
  String? _remoteUid;
  bool _isHost = false;
  bool _closed = false;
  bool _clipboardEnabled = false;
  bool _backgroundExecutionEnabled = false;
  Future<void>? _rendererInitialization;
  String? _lastClipboardText;
  final List<RTCIceCandidate> _pendingCandidates = [];

  Future<void> initialize() =>
      _rendererInitialization ??= remoteRenderer.initialize();
  String? get sessionId => _sessionId;

  Future<void> connectAsHost(String sessionId) async {
    await _prepare(sessionId, host: true);
    try {
      // Initialize the visible foreground notification first. Battery-optimization
      // exemptions are deliberately not requested; they are not required for consent.
      final backgroundReady = await FlutterBackground.initialize(
        androidConfig: const FlutterBackgroundAndroidConfig(
          notificationTitle: 'Remote Two screen sharing',
          notificationText: 'Your screen is being shared in an approved support session',
          notificationImportance: AndroidNotificationImportance.normal,
          notificationIcon: AndroidResource(name: 'remote_two_notification', defType: 'drawable'),
          shouldRequestBatteryOptimizationsOff: false,
          showBadge: false,
        ),
      );
      if (!backgroundReady) throw StateError('Could not initialize the screen-sharing notification');
      // Acquire the microphone permission before starting the combined microphone
      // and MediaProjection foreground service on Android 14+.
      _localAudio = await navigator.mediaDevices.getUserMedia(
        <String, dynamic>{'audio': true, 'video': false},
      );
      // Request and store the MediaProjection token, then start the FGS before
      // getDisplayMedia consumes that token to create the screen capturer.
      final captureAllowed = await Helper.requestCapturePermission();
      if (!captureAllowed) throw StateError('Screen-capture consent was denied');
      _backgroundExecutionEnabled = await FlutterBackground.enableBackgroundExecution();
      if (!_backgroundExecutionEnabled) throw StateError('Could not start the visible screen-sharing foreground service');
      _screenStream = await navigator.mediaDevices.getDisplayMedia(
        <String, dynamic>{'video': true, 'audio': false},
      );
      for (final track in _screenStream!.getVideoTracks()) {
        await _peer!.addTrack(track, _screenStream!);
      }
      for (final track in _localAudio!.getAudioTracks()) {
        await _peer!.addTrack(track, _localAudio!);
      }
      final channel = await _peer!.createDataChannel(
        'remote-two-control', RTCDataChannelInit()..ordered = true,
      );
      _attachDataChannel(channel);
      final offer = await _peer!.createOffer();
      await _peer!.setLocalDescription(offer);
      await _coordinator.writeDescription(sessionId, 'offer', {
        'type': offer.type, 'sdp': offer.sdp,
      });
      _descriptionSubscription = _coordinator.watchDescription(sessionId, 'answer').listen((event) async {
        final value = event.snapshot.value;
        if (value is! Map || _peer == null || await _peer!.getRemoteDescription() != null) return;
        try {
          await _peer!.setRemoteDescription(RTCSessionDescription(
            value['sdp'] as String?, value['type'] as String?,
          ));
          await _flushCandidates();
        } catch (_) {}
      });
      _watchCandidates(sessionId, _remoteUid!);
    } catch (_) {
      await close();
      rethrow;
    }
  }

  Future<void> connectAsRequester(String sessionId) async {
    await _prepare(sessionId, host: false);
    _descriptionSubscription = _coordinator.watchDescription(sessionId, 'offer').listen((event) async {
      final value = event.snapshot.value;
      if (value is! Map || _peer == null || await _peer!.getRemoteDescription() != null) return;
      try {
        await _peer!.setRemoteDescription(RTCSessionDescription(
          value['sdp'] as String?, value['type'] as String?,
        ));
        await _flushCandidates();
        _localAudio = await navigator.mediaDevices.getUserMedia(
          <String, dynamic>{'audio': true, 'video': false},
        );
        for (final track in _localAudio!.getAudioTracks()) {
          await _peer!.addTrack(track, _localAudio!);
        }
        final answer = await _peer!.createAnswer();
        await _peer!.setLocalDescription(answer);
        await _coordinator.writeDescription(sessionId, 'answer', {
          'type': answer.type, 'sdp': answer.sdp,
        });
      } catch (error) {
        await close();
        rethrow;
      }
    });
    _peer!.onDataChannel = _attachDataChannel;
    _watchCandidates(sessionId, _remoteUid!);
  }

  Future<void> _prepare(String id, {required bool host}) async {
    await close();
    _closed = false;
    final session = await _coordinator.getSession(id);
    final hostUid = session['hostUid'] as String?;
    final requester = session['requesterUid'] as String?;
    final expiry = (session['sessionExpiresAt'] as num?)?.toInt() ?? 0;
    if (session['status'] != 'approved' || expiry <= DateTime.now().millisecondsSinceEpoch) {
      throw StateError('Session is not approved or has expired');
    }
    final authUid = await _coordinator.currentUid;
    if (host ? authUid != hostUid : authUid != requester) {
      throw StateError('This account is not an expected session participant');
    }
    _sessionId = id;
    _localUid = authUid;
    _remoteUid = host ? requester : hostUid;
    _isHost = host;
    await initialize();
    final iceServers = <Map<String, dynamic>>[
      {'urls': 'stun:stun.l.google.com:19302'},
    ];
    const turnUrl = String.fromEnvironment('TURN_URL');
    const turnUsername = String.fromEnvironment('TURN_USERNAME');
    const turnCredential = String.fromEnvironment('TURN_CREDENTIAL');
    if (turnUrl.isNotEmpty && turnUsername.isNotEmpty && turnCredential.isNotEmpty) {
      iceServers.add({
        'urls': turnUrl, 'username': turnUsername, 'credential': turnCredential,
      });
    }
    _peer = await createPeerConnection({
      'sdpSemantics': 'unified-plan',
      'iceServers': iceServers,
    });
    _peer!.onIceCandidate = (candidate) {
      if (candidate.candidate == null || _closed) return;
      _coordinator.addIceCandidate(id, {
        'candidate': candidate.candidate,
        'sdpMid': candidate.sdpMid,
        'sdpMLineIndex': candidate.sdpMLineIndex,
      });
    };
    _peer!.onTrack = (event) async {
      if (event.streams.isNotEmpty) {
        remoteRenderer.srcObject = event.streams.first;
      }
    };
    _sessionSubscription = _coordinator.watchSession(id).listen((current) {
      final currentExpiry = (current?['sessionExpiresAt'] as num?)?.toInt() ?? 0;
      if (current == null || current['status'] != 'approved' ||
          currentExpiry <= DateTime.now().millisecondsSinceEpoch) {
        close();
      }
    });
    _expiryTimer = Timer.periodic(const Duration(seconds: 5), (_) async {
      if (_closed) return;
      try {
        final current = await _coordinator.getSession(id);
        final currentExpiry = (current['sessionExpiresAt'] as num?)?.toInt() ?? 0;
        if (current['status'] != 'approved' ||
            currentExpiry <= DateTime.now().millisecondsSinceEpoch) {
          await close();
        }
      } catch (_) {
        await close();
      }
    });
  }

  void _watchCandidates(String sessionId, String remoteUid) {
    _candidateSubscription = _coordinator.watchRemoteCandidates(sessionId, remoteUid).listen((event) async {
      final raw = event.snapshot.value;
      if (raw is! Map || _peer == null || _closed) return;
      final candidate = RTCIceCandidate(
        raw['candidate'] as String?, raw['sdpMid'] as String?,
        (raw['sdpMLineIndex'] as num?)?.toInt(),
      );
      if (await _peer!.getRemoteDescription() == null) {
        _pendingCandidates.add(candidate);
      } else {
        try { await _peer!.addCandidate(candidate); } catch (_) {}
      }
    });
  }

  Future<void> _flushCandidates() async {
    final peer = _peer;
    if (peer == null) return;
    for (final candidate in List<RTCIceCandidate>.from(_pendingCandidates)) {
      try { await peer.addCandidate(candidate); } catch (_) {}
    }
    _pendingCandidates.clear();
  }

  void _attachDataChannel(RTCDataChannel channel) {
    _input = channel;
    channel.onMessage = (message) async {
      if (message.isBinary || _closed) return;
      final id = _sessionId;
      if (id == null) return;
      try {
        final packet = jsonDecode(message.text);
        if (packet is! Map || packet['sessionId'] != id) return;
        final session = await _coordinator.getSession(id);
        final expiry = (session['sessionExpiresAt'] as num?)?.toInt() ?? 0;
        final valid = session['status'] == 'approved' &&
            session['hostUid'] == (_isHost ? _localUid : _remoteUid) &&
            session['requesterUid'] == (_isHost ? _remoteUid : _localUid) &&
            expiry > DateTime.now().millisecondsSinceEpoch;
        if (!valid) return;
        if (packet['type'] == 'clipboard') {
          if (!_clipboardEnabled) return;
          final text = packet['text'];
          if (text is String && text.length <= 100000 && text != _lastClipboardText) {
            _lastClipboardText = text;
            await Clipboard.setData(ClipboardData(text: text));
          }
          return;
        }
        if (!_isHost || packet['type'] != 'input') return;
        final action = packet['action'] as String?;
        final args = packet['args'];
        if (action == null || args is! Map) return;
        await NativeBridge.performRemoteAction(action, sessionId: id,
          x: (args['x'] as num?)?.toDouble(), y: (args['y'] as num?)?.toDouble(),
          endX: (args['endX'] as num?)?.toDouble(), endY: (args['endY'] as num?)?.toDouble(),
          durationMs: (args['durationMs'] as num?)?.toInt(), distance: (args['distance'] as num?)?.toDouble(),
          phase: args['phase'] as String?, key: args['key'] as String?, text: args['text'] as String?,
          keyCode: (args['keyCode'] as num?)?.toInt(), keyDown: args['keyDown'] as bool?,
        );
      } catch (_) {
        // Ignore malformed, stale, or unauthorized packets.
      }
    };
  }

  Future<bool> _send(Map<String, dynamic> packet) async {
    final channel = _input;
    final id = _sessionId;
    if (_closed || id == null || channel == null ||
        channel.state != RTCDataChannelState.RTCDataChannelOpen) {
      return false;
    }
    packet['sessionId'] = id;
    await channel.send(RTCDataChannelMessage(jsonEncode(packet)));
    return true;
  }

  Future<bool> sendInput(String action, {Map<String, dynamic> args = const {}}) =>
      _send({'type': 'input', 'action': action, 'args': args});

  void setClipboardSync(bool enabled) {
    _clipboardEnabled = enabled;
    _clipboardTimer?.cancel();
    if (!enabled) return;
    _clipboardTimer = Timer.periodic(const Duration(seconds: 2), (_) async {
      if (_closed || !_clipboardEnabled) return;
      try {
        final data = await Clipboard.getData('text/plain');
        final text = data?.text;
        if (text == null || text.length > 100000 || text == _lastClipboardText) return;
        _lastClipboardText = text;
        await _send({'type': 'clipboard', 'text': text});
      } catch (_) {}
    });
  }

  Future<void> close() async {
    _closed = true;
    _clipboardTimer?.cancel();
    _clipboardTimer = null;
    _expiryTimer?.cancel();
    _expiryTimer = null;
    await _sessionSubscription?.cancel();
    _sessionSubscription = null;
    _clipboardEnabled = false;
    await _descriptionSubscription?.cancel();
    await _candidateSubscription?.cancel();
    _descriptionSubscription = null;
    _candidateSubscription = null;
    try { await _input?.close(); } catch (_) {}
    _input = null;
    try { await _screenStream?.dispose(); } catch (_) {}
    _screenStream = null;
    try { await _localAudio?.dispose(); } catch (_) {}
    _localAudio = null;
    if (_backgroundExecutionEnabled) {
      try { await FlutterBackground.disableBackgroundExecution(); } catch (_) {}
      _backgroundExecutionEnabled = false;
    }
    try { remoteRenderer.srcObject = null; } catch (_) {}
    try { await _peer?.close(); } catch (_) {}
    _peer = null;
    _pendingCandidates.clear();
    _sessionId = null;
    _remoteUid = null;
    _localUid = null;
  }

  Future<void> dispose() async {
    await close();
    await remoteRenderer.dispose();
  }
}
