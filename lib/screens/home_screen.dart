import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_webrtc/flutter_webrtc.dart';
import '../services/device_registry.dart';
import '../services/native_bridge.dart';
import '../services/session_coordinator.dart';
import '../services/remote_session_transport.dart';

class HomeScreen extends StatefulWidget {
  const HomeScreen({super.key});
  @override
  State<HomeScreen> createState() => _HomeScreenState();
}

class _HomeScreenState extends State<HomeScreen> {
  String status = 'Not registered';
  bool busy = false;
  bool clipboardSync = false;
  Offset? gestureStart;
  String? deviceId;
  final hostUidController = TextEditingController();
  final sessionIdController = TextEditingController();
  final keyboardTextController = TextEditingController();
  final sessions = SessionCoordinator();
  final transport = RemoteSessionTransport();

  @override
  void initState() {
    super.initState();
    transport.initialize();
  }

  Future<void> _run(String label, Future<Object?> Function() action) async {
    setState(() { busy = true; status = '$label…'; });
    try {
      final result = await action();
      if (mounted) setState(() => status = '$label: $result');
    } catch (e) {
      if (mounted) setState(() => status = '$label failed: $e');
    } finally {
      if (mounted) setState(() => busy = false);
    }
  }

  Future<void> register() async {
    await _run('Register device', () async {
      deviceId = await DeviceRegistry().registerThisDevice();
      return deviceId!;
    });
  }

  Future<void> requestSession() => _run('Request support session', () async {
    if (deviceId == null) throw StateError('Register this device first');
    final id = await sessions.requestSession(hostUid: hostUidController.text, requesterDeviceId: deviceId!);
    sessionIdController.text = id;
    return id;
  });

  Future<void> connectRequester() => _run('Connect as requester', () async {
    await transport.connectAsRequester(sessionIdController.text.trim());
    transport.setClipboardSync(clipboardSync);
    return 'Answering host media offer; waiting for connection';
  });

  Future<void> connectHost() => _run('Connect as approved host', () async {
    await transport.connectAsHost(sessionIdController.text.trim());
    transport.setClipboardSync(clipboardSync);
    return 'Screen and microphone tracks offered; waiting for requester';
  });


  Offset? _mapRemotePoint(Offset local, Size box) {
    final width = transport.remoteRenderer.videoWidth.toDouble();
    final height = transport.remoteRenderer.videoHeight.toDouble();
    if (width <= 0 || height <= 0 || box.isEmpty) return null;
    final scale = (box.width / width).clamp(0.0, double.infinity) <
            (box.height / height).clamp(0.0, double.infinity)
        ? box.width / width : box.height / height;
    final renderedWidth = width * scale;
    final renderedHeight = height * scale;
    final left = (box.width - renderedWidth) / 2;
    final top = (box.height - renderedHeight) / 2;
    final x = local.dx - left;
    final y = local.dy - top;
    if (x < 0 || y < 0 || x > renderedWidth || y > renderedHeight) return null;
    return Offset((x / renderedWidth) * width, (y / renderedHeight) * height);
  }

  void _sendRemoteTap(TapUpDetails details, Size size) {
    final point = _mapRemotePoint(details.localPosition, size);
    if (point != null) transport.sendInput('tap', args: {'x': point.dx, 'y': point.dy});
  }

  void _sendRemoteLongPress(LongPressStartDetails details, Size size) {
    final point = _mapRemotePoint(details.localPosition, size);
    if (point != null) {
      transport.sendInput('longPress', args: {
        'x': point.dx, 'y': point.dy, 'durationMs': 850,
      });
    }
  }

  Future<void> sendRemoteText() => _run('Send keyboard text', () async {
    final text = keyboardTextController.text;
    if (text.isEmpty) return 'Nothing to send';
    final sent = await transport.sendInput('typeText', args: {'text': text});
    if (sent) keyboardTextController.clear();
    return sent ? 'Text sent through WebRTC' : 'DataChannel is not connected';
  });

  Future<void> sendRemoteKey(String name, int keyCode, bool down) async {
    await transport.sendInput('hardwareKey', args: {'key': name, 'keyCode': keyCode, 'keyDown': down});
  }

  KeyEventResult handleRemoteHardwareKey(FocusNode node, KeyEvent event) {
    final label = event.logicalKey.keyLabel.toLowerCase();
    const codes = <String, int>{
      'enter': 66, 'backspace': 67, 'delete': 112, 'tab': 61,
      'arrow left': 21, 'arrow right': 22, 'arrow up': 19, 'arrow down': 20,
      'home': 122, 'end': 123, 'escape': 111, 'page up': 92, 'page down': 93,
      'insert': 124, 'caps lock': 115, 'shift': 59, 'control': 113,
      'alt': 57, 'meta': 117, 'space': 62,
      'f1': 131, 'f2': 132, 'f3': 133, 'f4': 134, 'f5': 135, 'f6': 136,
      'f7': 137, 'f8': 138, 'f9': 139, 'f10': 140, 'f11': 141, 'f12': 142,
    };
    final code = codes[label];
    if (code == null) return KeyEventResult.ignored;
    final down = event is KeyDownEvent;
    if (down || event is KeyUpEvent) {
      sendRemoteKey(label, code, down);
      return KeyEventResult.handled;
    }
    return KeyEventResult.ignored;
  }

  @override
  void dispose() {
    hostUidController.dispose();
    sessionIdController.dispose();
    keyboardTextController.dispose();
    transport.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => Scaffold(
    appBar: AppBar(title: const Text('Remote Two')),
    body: ListView(padding: const EdgeInsets.all(20), children: [
      const Icon(Icons.devices_other, size: 64),
      const SizedBox(height: 12),
      const Text('Remote support', textAlign: TextAlign.center,
        style: TextStyle(fontSize: 24, fontWeight: FontWeight.bold)),
      const SizedBox(height: 12),
      Text(status, textAlign: TextAlign.center),
      const SizedBox(height: 20),
      FilledButton(onPressed: busy ? null : register, child: const Text('Register this device')),
      TextField(controller: hostUidController, decoration: const InputDecoration(labelText: 'Host Firebase user UID', hintText: 'Enter the other device owner UID')),
      OutlinedButton(onPressed: busy ? null : requestSession, child: const Text('Request an approved support session')),
      TextField(controller: sessionIdController, decoration: const InputDecoration(labelText: 'Session ID')),
      Wrap(spacing: 8, children: [
        OutlinedButton(onPressed: busy ? null : connectRequester, child: const Text('Connect as requester')),
        OutlinedButton(onPressed: busy ? null : connectHost, child: const Text('Connect as approved host')),
        OutlinedButton(onPressed: busy ? null : () => _run('Close connection', () async {
          final id = sessionIdController.text.trim();
          await transport.close();
          if (id.isNotEmpty) {
            try { await sessions.closeSession(id); } catch (_) {}
            await NativeBridge.revokeInputSession(id);
          }
          return 'Disconnected and local input lease revoked';
        }), child: const Text('Disconnect')),
      ]),
      const SizedBox(height: 12),
      SwitchListTile(
        contentPadding: EdgeInsets.zero,
        title: const Text('Clipboard synchronization'),
        subtitle: const Text('Opt in on both devices. Plain text only; sync runs while this screen is active.'),
        value: clipboardSync,
        onChanged: (value) { setState(() => clipboardSync = value); transport.setClipboardSync(value); },
      ),
      const Text('Incoming support requests', style: TextStyle(fontWeight: FontWeight.bold)),
      StreamBuilder<List<Map<String, dynamic>>>(
        stream: sessions.watchIncoming(),
        builder: (context, snapshot) {
          final requests = snapshot.data ?? const <Map<String, dynamic>>[];
          if (requests.isEmpty) return const Text('No pending requests.');
          return Column(children: requests.map((request) {
            final id = request['sessionId'] as String;
            final requester = request['requesterUid'] as String? ?? 'Unknown requester';
            return Card(child: ListTile(
              title: Text('Request from $requester'),
              subtitle: Text('Session $id'),
              trailing: Wrap(spacing: 4, children: [
                IconButton(tooltip: 'Approve', icon: const Icon(Icons.check_circle_outline), onPressed: () => _run('Approve request', () async {
                  await sessions.approve(id);
                  sessionIdController.text = id;
                  final expiry = DateTime.now().add(const Duration(minutes: 10)).millisecondsSinceEpoch;
                  await NativeBridge.authorizeInputSession(id, expiry);
                  return 'Approved; local input lease issued';
                })),
                IconButton(tooltip: 'Deny', icon: const Icon(Icons.cancel_outlined), onPressed: () => _run('Deny request', () => sessions.deny(id))),
              ]),
            ));
          }).toList());
        },
      ),
      OutlinedButton(onPressed: busy ? null : () => _run('Accessibility settings', NativeBridge.openAccessibilitySettings),
        child: const Text('Enable remote input accessibility')),
      const Divider(height: 28),
      const Text('Remote keyboard and navigation', style: TextStyle(fontWeight: FontWeight.bold)),
      Focus(onKeyEvent: handleRemoteHardwareKey, child: TextField(controller: keyboardTextController, minLines: 1, maxLines: 3,
        decoration: const InputDecoration(labelText: 'Type using this device keyboard', hintText: 'Text is sent using the active keyboard layout'), onSubmitted: (_) => sendRemoteText())),
      FilledButton(onPressed: busy ? null : sendRemoteText, child: const Text('Send text to remote device')),
      Wrap(spacing: 6, children: [
        for (final item in const [('Back', 'back'), ('Home', 'home'), ('Recents', 'recents')])
          OutlinedButton(onPressed: () => transport.sendInput(item.$2), child: Text(item.$1)),
        OutlinedButton(onPressed: () => transport.sendInput('imeEnter'), child: const Text('Enter')),
        OutlinedButton(onPressed: () => transport.sendInput('key', args: {'key': 'backspace'}), child: const Text('Backspace')),
      ]),
      const Divider(height: 28),
      const Text('Remote live screen and audio', style: TextStyle(fontWeight: FontWeight.bold)),
      Padding(
        padding: const EdgeInsets.symmetric(vertical: 12),
        child: AspectRatio(
          aspectRatio: 16 / 9,
          child: Container(
            color: Colors.black,
            alignment: Alignment.center,
            child: LayoutBuilder(builder: (context, constraints) {
              final size = Size(constraints.maxWidth, constraints.maxHeight);
              return GestureDetector(
                behavior: HitTestBehavior.opaque,
                onTapUp: (details) => _sendRemoteTap(details, size),
                onLongPressStart: (details) => _sendRemoteLongPress(details, size),
                onPanStart: (details) => gestureStart = _mapRemotePoint(details.localPosition, size),
                onPanEnd: (details) {
                  final start = gestureStart;
                  final end = _mapRemotePoint(details.localPosition, size);
                  gestureStart = null;
                  if (start != null && end != null) {
                    transport.sendInput('swipe', args: {
                      'x': start.dx, 'y': start.dy, 'endX': end.dx, 'endY': end.dy,
                      'durationMs': 350,
                    });
                  }
                },
                child: RTCVideoView(transport.remoteRenderer, objectFit: RTCVideoViewObjectFit.RTCVideoViewObjectFitContain),
              );
            }),
          ),
        ),
      ),
      const Text('Host: tap Connect as approved host and accept Android screen-capture consent and microphone permission. Requester: tap Connect as requester. Audio is sent in both directions. The remote video appears here after WebRTC negotiation.'),
      const Divider(height: 28),
      const Text('Remote input status', style: TextStyle(fontWeight: FontWeight.bold)),
      const Text('Remote input packets now use an ordered WebRTC DataChannel after Firebase approval. The host rechecks the session participant and expiry before forwarding actions to the local AccessibilityService. Text is committed using the keyboard layout active on the controller device. Android does not allow ordinary apps to inject arbitrary system-wide hardware keys; API 33+ key events use the focused accessibility input connection where available.'),
    ]),
  );
}
