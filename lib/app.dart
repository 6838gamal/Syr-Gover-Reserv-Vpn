import 'package:flutter/material.dart';

import 'screens/home_screen.dart';

class MyVpnApp extends StatelessWidget {
  const MyVpnApp({super.key});

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      title: 'SY VPN',
      debugShowCheckedModeBanner: false,
      theme: ThemeData(
        useMaterial3: true,
        colorSchemeSeed: const Color(0xFF3B82F6),
        brightness: Brightness.dark,
        fontFamily: 'Tajawal', // ✅ الخط في عموم التطبيق
      ),
      home: const HomeScreen(),
    );
  }
}
