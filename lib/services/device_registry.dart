import 'package:firebase_auth/firebase_auth.dart';
import 'package:firebase_database/firebase_database.dart';
import 'package:device_info_plus/device_info_plus.dart';
import 'package:uuid/uuid.dart';

class DeviceRegistry {
  DeviceRegistry({FirebaseAuth? auth, FirebaseDatabase? database})
      : _auth = auth ?? FirebaseAuth.instance,
        _db = database ?? FirebaseDatabase.instance;

  final FirebaseAuth _auth;
  final FirebaseDatabase _db;

  Future<String> registerThisDevice() async {
    final credential = _auth.currentUser == null
        ? await _auth.signInAnonymously()
        : null;
    final uid = credential?.user?.uid ?? _auth.currentUser!.uid;
    final info = await DeviceInfoPlugin().androidInfo;
    final deviceId = const Uuid().v4();
    final ref = _db.ref('users/$uid/devices/$deviceId');
    await ref.child('presence').onDisconnect().set('offline');
    await ref.set({
      'deviceId': deviceId,
      'label': '${info.manufacturer} ${info.model}',
      'androidSdk': info.version.sdkInt,
      'platform': 'android',
      'createdAt': ServerValue.timestamp,
      'presence': 'online',
    });
    return deviceId;
  }
}
