import 'dart:async';
import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';

class NativeDurationRange {
  const NativeDurationRange(this.start, this.end);
  final Duration start;
  final Duration end;
}

class VideoTrack {
  const VideoTrack({required this.id, this.width, this.height, this.bitrate, this.label});
  final String id;
  final int? width;
  final int? height;
  final int? bitrate;
  final String? label;
}

class NativeVideoValue {
  const NativeVideoValue({
    this.isInitialized = false,
    this.isPlaying = false,
    this.isBuffering = false,
    this.isCompleted = false,
    this.hasError = false,
    this.errorDescription,
    this.duration = Duration.zero,
    this.position = Duration.zero,
    this.buffered = const [],
    this.size = Size.zero,
    this.volume = 1.0,
  });
  final bool isInitialized, isPlaying, isBuffering, isCompleted, hasError;
  final String? errorDescription;
  final Duration duration, position;
  final List<NativeDurationRange> buffered;
  final Size size;
  final double volume;
  NativeVideoValue copyWith({
    bool? isInitialized, bool? isPlaying, bool? isBuffering, bool? isCompleted,
    bool? hasError, String? errorDescription, Duration? duration, Duration? position,
    List<NativeDurationRange>? buffered, Size? size, double? volume,
  }) => NativeVideoValue(
    isInitialized: isInitialized ?? this.isInitialized,
    isPlaying: isPlaying ?? this.isPlaying,
    isBuffering: isBuffering ?? this.isBuffering,
    isCompleted: isCompleted ?? this.isCompleted,
    hasError: hasError ?? this.hasError,
    errorDescription: errorDescription ?? this.errorDescription,
    duration: duration ?? this.duration,
    position: position ?? this.position,
    buffered: buffered ?? this.buffered,
    size: size ?? this.size,
    volume: volume ?? this.volume,
  );
}

class NativeExoPlayerController extends ChangeNotifier {
  NativeExoPlayerController._(this.playerId, this.textureId);
  static const MethodChannel _channel = MethodChannel('moviefox/native_exoplayer');
  final int playerId;
  final int textureId;
  StreamSubscription<dynamic>? _events;
  NativeVideoValue value = const NativeVideoValue();
  bool _disposed = false;
  final Completer<void> _initialized = Completer<void>();

  Future<void> initialize() => _initialized.future;

  static Future<NativeExoPlayerController> create({
    required String uri,
    Map<String, String> headers = const {},
    bool isFile = false,
  }) async {
    final created = await _channel.invokeMapMethod<String, dynamic>('create', {
      'uri': uri, 'headers': headers, 'isFile': isFile,
    });
    final id = created?['playerId'] as int?;
    final textureId = created?['textureId'] as int?;
    if (id == null || textureId == null) throw StateError('Native ExoPlayer did not return player/texture ids');
    final controller = NativeExoPlayerController._(id, textureId);
    controller._events = EventChannel('moviefox/native_exoplayer/events/$id')
        .receiveBroadcastStream().listen(controller._onEvent, onError: (Object error) {
      controller.value = controller.value.copyWith(hasError: true, errorDescription: error.toString());
      controller.notifyListeners();
    });
    return controller;
  }

  void _onEvent(dynamic raw) {
    if (_disposed || raw is! Map) return;
    final m = Map<Object?, Object?>.from(raw);
    Duration d(int? ms) => Duration(milliseconds: ms ?? 0);
    final bufferedEnd = d(m['bufferedPosition'] as int?);
    final initialized = m['initialized'] == true;
    final error = m['error']?.toString();
    value = NativeVideoValue(
      isInitialized: initialized,
      isPlaying: m['isPlaying'] == true,
      isBuffering: m['isBuffering'] == true,
      isCompleted: m['isCompleted'] == true,
      hasError: error != null,
      errorDescription: error,
      duration: d(m['duration'] as int?),
      position: d(m['position'] as int?),
      buffered: bufferedEnd > Duration.zero ? [NativeDurationRange(Duration.zero, bufferedEnd)] : const [],
      size: Size((m['width'] as num?)?.toDouble() ?? 0, (m['height'] as num?)?.toDouble() ?? 0),
      volume: (m['volume'] as num?)?.toDouble() ?? 1.0,
    );
    if (initialized && !_initialized.isCompleted) _initialized.complete();
    if (error != null && !_initialized.isCompleted) _initialized.completeError(StateError(error));
    notifyListeners();
  }

  Future<T?> _call<T>(String method, [Object? args]) =>
      _channel.invokeMethod<T>(method, {'playerId': playerId, if (args is Map) ...args});

  Future<void> play() async { await _call<void>('play'); }
  Future<void> pause() async { await _call<void>('pause'); }
  Future<void> seekTo(Duration position) async {
    await _call<void>('seekTo', {'position': position.inMilliseconds});
  }
  Future<void> setVolume(double volume) async { await _call<void>('setVolume', {'volume': volume}); }
  Future<void> setPlaybackSpeed(double speed) async { await _call<void>('setSpeed', {'speed': speed}); }
  Future<void> setLooping(bool looping) async { await _call<void>('setLooping', {'looping': looping}); }

  Future<List<VideoTrack>> getVideoTracks() async {
    final rows = await _call<List<dynamic>>('getTracks') ?? const [];
    return rows.whereType<Map>().map((m) => VideoTrack(
      id: m['id'].toString(),
      width: (m['width'] as num?)?.toInt(),
      height: (m['height'] as num?)?.toInt(),
      bitrate: (m['bitrate'] as num?)?.toInt(),
      label: m['label']?.toString(),
    )).toList();
  }

  Future<void> selectVideoTrack(VideoTrack track) async {
    final parts = track.id.split(':');
    if (parts.length != 2) return;
    await _call<void>('selectTrack', {'groupIndex': int.parse(parts[0]), 'trackIndex': int.parse(parts[1])});
  }

  Widget buildVideoView() => Texture(textureId: textureId, filterQuality: FilterQuality.low);

  Future<void> dispose() async {
    if (_disposed) return;
    _disposed = true;
    await _events?.cancel();
    await _call<void>('dispose');
    super.dispose();
  }
}
