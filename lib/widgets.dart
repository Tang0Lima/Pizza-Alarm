import 'package:flutter/material.dart';
import 'package:url_launcher/url_launcher.dart';

import 'native.dart';

Future<void> openUrl(String url) async {
  await launchUrl(Uri.parse(url), mode: LaunchMode.externalApplication);
}

String fmtDist(num m) {
  if (m >= 1000) return '${(m / 1000).toStringAsFixed(m >= 10000 ? 0 : 1).replaceAll('.', ',')} km';
  return '${(m / 10).round() * 10} m';
}

String fmtDate(int ms) {
  if (ms <= 0) return 'nie';
  final d = DateTime.fromMillisecondsSinceEpoch(ms);
  String two(int x) => x.toString().padLeft(2, '0');
  return '${two(d.day)}.${two(d.month)}.${d.year} ${two(d.hour)}:${two(d.minute)}';
}

/// Text zur nächsten automatischen Aktualisierung (läuft beim Start des Warners).
String nextAuto(int updatedMs, int days, {bool empty = false}) {
  final due = updatedMs <= 0 || empty
      ? DateTime.now()
      : DateTime.fromMillisecondsSinceEpoch(updatedMs).add(Duration(days: days));
  if (!due.isAfter(DateTime.now())) {
    return 'Nächste Aktualisierung: fällig, beim nächsten Start des Warners';
  }
  String two(int x) => x.toString().padLeft(2, '0');
  return 'Nächste Aktualisierung: ab ${two(due.day)}.${two(due.month)}.${due.year} '
      '${two(due.hour)}:${two(due.minute)} (beim nächsten Start des Warners)';
}

/// Rundes Tempolimit-Schild. limit: 0 unbekannt, -2 frei, 7 Schrittgeschwindigkeit.
class LimitSign extends StatelessWidget {
  final int limit;
  final double size;
  final bool estimated;
  const LimitSign({super.key, required this.limit, this.size = 64, this.estimated = false});

  @override
  Widget build(BuildContext context) {
    if (limit == 0) {
      return Container(
        width: size,
        height: size,
        alignment: Alignment.center,
        decoration: BoxDecoration(shape: BoxShape.circle, border: Border.all(color: Colors.grey, width: size * 0.05)),
        child: Text('?', style: TextStyle(fontSize: size * 0.42, color: Colors.grey, fontWeight: FontWeight.bold)),
      );
    }
    if (limit == -2) {
      return Container(
        width: size,
        height: size,
        decoration: const BoxDecoration(shape: BoxShape.circle, color: Colors.white),
        child: CustomPaint(painter: _EndPainter()),
      );
    }
    final label = limit == 7 ? 'Schritt' : '$limit';
    return Container(
      width: size,
      height: size,
      alignment: Alignment.center,
      decoration: BoxDecoration(
        shape: BoxShape.circle,
        color: Colors.white,
        border: Border.all(color: estimated ? Colors.grey : const Color(0xFFD32F2F), width: size * 0.11),
      ),
      child: FittedBox(
        child: Padding(
          padding: EdgeInsets.all(size * 0.06),
          child: Text(label,
              style: TextStyle(fontSize: size * 0.4, color: Colors.black, fontWeight: FontWeight.w800)),
        ),
      ),
    );
  }
}

class _EndPainter extends CustomPainter {
  @override
  void paint(Canvas c, Size s) {
    final p = Paint()
      ..color = Colors.black87
      ..strokeWidth = s.width * 0.06;
    for (var i = -1; i <= 1; i++) {
      final o = i * s.width * 0.09;
      c.drawLine(Offset(s.width * 0.22 + o, s.height * 0.78 + o), Offset(s.width * 0.78 + o, s.height * 0.22 + o), p);
    }
  }

  @override
  bool shouldRepaint(covariant CustomPainter oldDelegate) => false;
}

Color poiColor(int type) => switch (type) {
      PoiType.fixed => const Color(0xFFD32F2F),
      PoiType.redlight => const Color(0xFFAD1457),
      PoiType.section => const Color(0xFF6A1B9A),
      PoiType.hotspot => const Color(0xFFEF6C00),
      PoiType.announced => const Color(0xFFF9A825),
      PoiType.danger => const Color(0xFF5D4037),
      PoiType.report => const Color(0xFF1565C0),
      _ => Colors.grey,
    };

IconData poiIcon(int type) => switch (type) {
      PoiType.fixed => Icons.photo_camera,
      PoiType.redlight => Icons.traffic,
      PoiType.section => Icons.straighten,
      PoiType.hotspot => Icons.local_police,
      PoiType.announced => Icons.campaign,
      PoiType.danger => Icons.warning_amber,
      PoiType.report => Icons.flag,
      _ => Icons.place,
    };

class PoiMarker extends StatelessWidget {
  final Poi poi;
  final VoidCallback? onTap;
  const PoiMarker({super.key, required this.poi, this.onTap});

  @override
  Widget build(BuildContext context) {
    final small = poi.type == PoiType.danger;
    return GestureDetector(
      onTap: onTap,
      child: Container(
        decoration: BoxDecoration(
          color: poiColor(poi.type),
          shape: BoxShape.circle,
          border: Border.all(color: Colors.white, width: 2),
          boxShadow: const [BoxShadow(blurRadius: 3, color: Colors.black38)],
        ),
        alignment: Alignment.center,
        child: Icon(poiIcon(poi.type), size: small ? 13 : 17, color: Colors.white),
      ),
    );
  }
}

class MeMarker extends StatelessWidget {
  final double heading;
  const MeMarker({super.key, this.heading = -1});

  @override
  Widget build(BuildContext context) {
    return Container(
      decoration: BoxDecoration(
        color: const Color(0xFF2979FF),
        shape: BoxShape.circle,
        border: Border.all(color: Colors.white, width: 3),
        boxShadow: const [BoxShadow(blurRadius: 4, color: Colors.black45)],
      ),
      child: heading >= 0
          ? Transform.rotate(
              angle: heading * 3.14159265 / 180,
              child: const Icon(Icons.navigation, size: 14, color: Colors.white),
            )
          : null,
    );
  }
}

void showPoiSheet(BuildContext context, Poi p, {VoidCallback? onDelete}) {
  showModalBottomSheet(
    context: context,
    showDragHandle: true,
    builder: (ctx) => SafeArea(
      child: Padding(
        padding: const EdgeInsets.fromLTRB(20, 0, 20, 16),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Row(children: [
              CircleAvatar(
                  backgroundColor: poiColor(p.type), child: Icon(poiIcon(p.type), color: Colors.white)),
              const SizedBox(width: 12),
              Expanded(child: Text(p.title, style: Theme.of(ctx).textTheme.titleLarge)),
              if (p.limit > 0) LimitSign(limit: p.limit, size: 44),
            ]),
            const SizedBox(height: 12),
            if (p.subtitle.isNotEmpty) Text(p.subtitle),
            const SizedBox(height: 6),
            Text(
              '${p.pos.latitude.toStringAsFixed(5)}, ${p.pos.longitude.toStringAsFixed(5)}',
              style: Theme.of(ctx).textTheme.bodySmall,
            ),
            if (p.type == PoiType.hotspot || p.type == PoiType.announced)
              const Padding(
                padding: EdgeInsets.only(top: 8),
                child: Text('Quelle: Pressemeldungen der Polizei (presseportal.de). Lage ist nur ungefähr (Straße).',
                    style: TextStyle(fontSize: 12)),
              ),
            if (p.type == PoiType.danger)
              const Padding(
                padding: EdgeInsets.only(top: 8),
                child: Text(
                    'Quelle: Unfallatlas, © Statistische Ämter des Bundes und der Länder, dl-de/by-2-0. '
                    'Häufung von Unfällen mit Personenschaden – hier wird oft kontrolliert.',
                    style: TextStyle(fontSize: 12)),
              ),
            if (p.id.startsWith('n') || p.id.startsWith('r'))
              TextButton.icon(
                onPressed: () => openUrl(
                    'https://www.openstreetmap.org/${p.id.startsWith('n') ? 'node' : 'relation'}/${p.id.substring(1)}'),
                icon: const Icon(Icons.open_in_new),
                label: const Text('In OpenStreetMap ansehen / korrigieren'),
              ),
            if (onDelete != null)
              Align(
                alignment: Alignment.centerRight,
                child: FilledButton.tonalIcon(
                  onPressed: () {
                    Navigator.pop(ctx);
                    onDelete();
                  },
                  icon: const Icon(Icons.delete_outline),
                  label: const Text('Meldung löschen'),
                ),
              ),
          ],
        ),
      ),
    ),
  );
}
