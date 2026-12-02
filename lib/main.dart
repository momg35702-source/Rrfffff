// Flutter's material library is still the stable cross-version UI API.
// ignore_for_file: deprecated_member_use
import 'package:firebase_core/firebase_core.dart';
import 'package:flutter/material.dart';
import 'screens/home_screen.dart';

Future<void> main() async {
  WidgetsFlutterBinding.ensureInitialized();
  await Firebase.initializeApp();
  runApp(const RemoteTwoApp());
}

class RemoteTwoApp extends StatelessWidget {
  const RemoteTwoApp({super.key});

  @override
  Widget build(BuildContext context) => MaterialApp(
        title: 'Remote Two',
        debugShowCheckedModeBanner: false,
        theme: ThemeData(colorSchemeSeed: const Color(0xFF1687E8), useMaterial3: true),
        home: const HomeScreen(),
      );
}
