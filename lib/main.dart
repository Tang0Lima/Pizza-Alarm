import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import 'drive_screen.dart';
import 'map_screen.dart';
import 'native.dart';
import 'route_screen.dart';
import 'settings_screen.dart';

Future<void> main() async {
  WidgetsFlutterBinding.ensureInitialized();
  SystemChrome.setEnabledSystemUIMode(SystemUiMode.edgeToEdge);
  SystemChrome.setSystemUIOverlayStyle(const SystemUiOverlayStyle(
    systemNavigationBarColor: Colors.transparent,
    statusBarColor: Colors.transparent,
  ));
  await AppState.I.init();
  runApp(const PizzaApp());
}

class PizzaApp extends StatelessWidget {
  const PizzaApp({super.key});

  @override
  Widget build(BuildContext context) {
    const seed = Color(0xFFE65100);
    return MaterialApp(
      title: 'Pizza-Alarm',
      debugShowCheckedModeBanner: false,
      theme: ThemeData(colorSchemeSeed: seed, useMaterial3: true, brightness: Brightness.light),
      darkTheme: ThemeData(colorSchemeSeed: seed, useMaterial3: true, brightness: Brightness.dark),
      themeMode: ThemeMode.system,
      home: const Shell(),
    );
  }
}

class Shell extends StatefulWidget {
  const Shell({super.key});

  @override
  State<Shell> createState() => _ShellState();
}

class _ShellState extends State<Shell> {
  int _tab = 0;
  final _routeKey = GlobalKey<RouteScreenState>();

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      body: IndexedStack(
        index: _tab,
        children: [
          DriveScreen(active: _tab == 0),
          MapScreen(active: _tab == 1),
          RouteScreen(key: _routeKey),
          const SettingsScreen(),
        ],
      ),
      // NavigationBar berücksichtigt die Android-Navigationsleiste selbst (SafeArea)
      bottomNavigationBar: NavigationBar(
        selectedIndex: _tab,
        onDestinationSelected: (i) => setState(() => _tab = i),
        destinations: const [
          NavigationDestination(icon: Icon(Icons.speed), label: 'Fahren'),
          NavigationDestination(icon: Icon(Icons.map_outlined), selectedIcon: Icon(Icons.map), label: 'Karte'),
          NavigationDestination(icon: Icon(Icons.alt_route), label: 'Route'),
          NavigationDestination(icon: Icon(Icons.tune), label: 'Einstellungen'),
        ],
      ),
    );
  }
}
