import 'package:firebase_auth/firebase_auth.dart';
import 'package:firebase_database/firebase_database.dart';
import 'package:uuid/uuid.dart';

/// Firebase control-plane for explicitly approved support sessions.
/// WebRTC media is intentionally separate; this class only coordinates identity,
/// approval state, SDP payloads and ICE candidate exchange.
class SessionCoordinator {
  SessionCoordinator({FirebaseAuth? auth, FirebaseDatabase? database})
      : _auth = auth ?? FirebaseAuth.instance,
        _db = database ?? FirebaseDatabase.instance;

  final FirebaseAuth _auth;
  final FirebaseDatabase _db;
  String get _uid => _auth.currentUser?.uid ?? (throw StateError('Sign in first'));
  Future<String> get currentUid async => _uid;
  DatabaseReference get _sessions => _db.ref('sessions');

  Future<String> requestSession({required String hostUid, required String requesterDeviceId}) async {
    final requester = _uid;
    final target = hostUid.trim();
    if (target.isEmpty || target == requester) throw ArgumentError('Enter another device owner UID');
    if (requesterDeviceId.isEmpty) throw ArgumentError('Register this device first');
    final id = const Uuid().v4();
    final now = DateTime.now().millisecondsSinceEpoch;
    final record = {
      'sessionId': id,
      'requesterUid': requester,
      'hostUid': target,
      'requesterDeviceId': requesterDeviceId,
      'status': 'pending',
      'createdAt': ServerValue.timestamp,
      'expiresAt': now + const Duration(minutes: 2).inMilliseconds,
      'protocolVersion': 2,
    };
    await _db.ref().update({
      'sessions/$id': record,
      'inbox/$target/$id': record,
    });
    return id;
  }

  Stream<List<Map<String, dynamic>>> watchIncoming() {
    return _db.ref('inbox/$_uid').onValue.map((event) {
      final value = event.snapshot.value;
      if (value is! Map) return <Map<String, dynamic>>[];
      final now = DateTime.now().millisecondsSinceEpoch;
      return value.entries.map((entry) {
        final item = Map<String, dynamic>.from(entry.value as Map);
        item['sessionId'] = entry.key.toString();
        return item;
      }).where((item) => item['status'] == 'pending' &&
          ((item['expiresAt'] as num?)?.toInt() ?? 0) > now).toList();
    });
  }

  Future<void> approve(String sessionId) => _changePending(sessionId, 'approved');
  Future<void> deny(String sessionId) => _changePending(sessionId, 'denied');

  Future<void> _changePending(String sessionId, String next) async {
    final uid = _uid;
    final ref = _sessions.child(sessionId);
    final result = await ref.runTransaction((current) {
      // Firebase Database's transaction callback receives the current value,
      // not a DataSnapshot. It may be null or any JSON-compatible value.
      if (current is! Map) return Transaction.abort();
      final data = Map<dynamic, dynamic>.from(current);
      if (data['hostUid'] != uid || data['status'] != 'pending') return Transaction.abort();
      final expiry = (data['expiresAt'] as num?)?.toInt() ?? 0;
      if (expiry <= DateTime.now().millisecondsSinceEpoch) return Transaction.abort();
      data['status'] = next;
      data['decidedAt'] = ServerValue.timestamp;
      if (next == 'approved') {
        data['approvedAt'] = ServerValue.timestamp;
        data['sessionExpiresAt'] = DateTime.now().add(const Duration(minutes: 10)).millisecondsSinceEpoch;
      }
      return Transaction.success(data);
    });
    if (!result.committed) throw StateError('Request is no longer pending or you are not its host');
    await _db.ref('inbox/$uid/$sessionId/status').set(next);
    await _db.ref('inbox/$uid/$sessionId/decidedAt').set(ServerValue.timestamp);
  }

  Future<Map<String, dynamic>> getSession(String sessionId) async {
    final snapshot = await _sessions.child(sessionId).get();
    final value = snapshot.value;
    if (value is! Map) throw StateError('Session not found');
    return Map<String, dynamic>.from(value);
  }

  Stream<Map<String, dynamic>?> watchSession(String sessionId) =>
      _sessions.child(sessionId).onValue.map((event) {
        final value = event.snapshot.value;
        return value is Map ? Map<String, dynamic>.from(value) : null;
      });

  Future<void> writeDescription(String sessionId, String kind, Map<String, dynamic> description) async {
    if (kind != 'offer' && kind != 'answer') throw ArgumentError('Unsupported SDP type');
    final session = await _sessions.child(sessionId).get();
    final data = session.value;
    if (data is! Map) throw StateError('Session not found');
    final uid = _uid;
    final approved = data['status'] == 'approved';
    final allowed = approved && (kind == 'offer'
        ? uid == data['hostUid']
        : uid == data['requesterUid']);
    if (!allowed || ((data['sessionExpiresAt'] as num?)?.toInt() ?? 0) <= DateTime.now().millisecondsSinceEpoch) {
      throw StateError('Session is not approved or has expired');
    }
    await _sessions.child(sessionId).child('signaling/$kind').set({
      'uid': uid,
      'type': description['type'],
      'sdp': description['sdp'],
      'writtenAt': ServerValue.timestamp,
    });
  }

  Future<void> addIceCandidate(String sessionId, Map<String, dynamic> candidate) async {
    final snap = await _sessions.child(sessionId).get();
    final data = snap.value;
    if (data is! Map || data['status'] != 'approved') throw StateError('Session is not approved');
    final uid = _uid;
    if (uid != data['requesterUid'] && uid != data['hostUid']) throw StateError('Not a session participant');
    final expiry = (data['sessionExpiresAt'] as num?)?.toInt() ?? 0;
    if (expiry <= DateTime.now().millisecondsSinceEpoch) throw StateError('Session expired');
    await _sessions.child(sessionId).child('signaling/candidates/$uid').push().set({
      'candidate': candidate['candidate'],
      'sdpMid': candidate['sdpMid'],
      'sdpMLineIndex': candidate['sdpMLineIndex'],
      'createdAt': ServerValue.timestamp,
    });
  }

  Stream<DatabaseEvent> watchDescription(String sessionId, String kind) {
    if (kind != 'offer' && kind != 'answer') throw ArgumentError('Unsupported SDP type');
    return _sessions.child('$sessionId/signaling/$kind').onValue;
  }

  Stream<DatabaseEvent> watchRemoteCandidates(String sessionId, String remoteUid) =>
      _sessions.child('$sessionId/signaling/candidates/$remoteUid').onChildAdded;

  Future<void> closeSession(String sessionId) async {
    final ref = _sessions.child(sessionId);
    final result = await ref.runTransaction((current) {
      // Firebase Database's transaction callback receives the current value,
      // not a DataSnapshot. It may be null or any JSON-compatible value.
      if (current is! Map) return Transaction.abort();
      final data = Map<dynamic, dynamic>.from(current);
      final uid = _uid;
      if (uid != data['hostUid'] && uid != data['requesterUid']) return Transaction.abort();
      data['status'] = 'closed';
      data['closedAt'] = ServerValue.timestamp;
      return Transaction.success(data);
    });
    if (!result.committed) throw StateError('Unable to close session');
  }

}
