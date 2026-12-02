import 'package:flutter/services.dart';

/// Native MediaProjection frames arrive as JPEG byte arrays. This is a local
/// capture bridge, not the WebRTC network video transport.


class NativeBridge {
  static const _channel = MethodChannel('com.remote.two/native');
  static const _frameChannel = EventChannel('com.remote.two/frames');
  static Stream<dynamic> get screenFrames => _frameChannel.receiveBroadcastStream();
  static Future<bool> requestScreenCapture() async =>
      await _channel.invokeMethod<bool>('requestScreenCapture') ?? false;
  static Future<bool> stopScreenCapture() async =>
      await _channel.invokeMethod<bool>('stopScreenCapture') ?? false;
  static Future<bool> accessibilityEnabled() async =>
      await _channel.invokeMethod<bool>('accessibilityEnabled') ?? false;
  /// Call only after the Firebase host-approval flow has verified the session.
  static Future<bool> authorizeInputSession(String sessionId, int expiresAtMs) async =>
      await _channel.invokeMethod<bool>('authorizeInputSession', {
        'sessionId': sessionId, 'expiresAtMs': expiresAtMs,
      }) ?? false;
  static Future<void> revokeInputSession([String? sessionId]) =>
      _channel.invokeMethod<void>('revokeInputSession', {'sessionId': sessionId});
  static Future<bool> openAccessibilitySettings() async =>
      await _channel.invokeMethod<bool>('openAccessibilitySettings') ?? false;
  static Future<bool> performRemoteAction(
    String action, {
    required String sessionId,
    double? x, double? y, double? endX, double? endY, int? durationMs,
    double? distance, String? phase, String? key, String? text, int? keyCode, bool? keyDown,
  }) async => await _channel.invokeMethod<bool>('performRemoteAction', {
    'action': action, 'sessionId': sessionId, 'x': x, 'y': y,
    'endX': endX, 'endY': endY, 'durationMs': durationMs,
    'distance': distance, 'phase': phase, 'key': key, 'text': text,
    'keyCode': keyCode, 'keyDown': keyDown,
  }) ?? false;
  static Future<String?> readClipboard() => _channel.invokeMethod<String>('readClipboard');
  static Future<void> writeClipboard(String text) =>
      _channel.invokeMethod<void>('writeClipboard', {'text': text});
}
