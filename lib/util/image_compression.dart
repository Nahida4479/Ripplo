import 'dart:typed_data';

import 'package:flutter/foundation.dart';
import 'package:image/image.dart' as img;

const int maxImageSide = 1600;
const int imageQuality = 80;

typedef CompressedImage = ({Uint8List bytes, String type});

CompressedImage? _compress(Uint8List bytes) {
  final decoded = img.decodeImage(bytes);
  if (decoded == null || decoded.hasAlpha || decoded.numFrames > 1) return null;
  var image = img.bakeOrientation(decoded);
  final longest = image.width > image.height ? image.width : image.height;
  if (longest > maxImageSide) {
    image = image.width >= image.height
        ? img.copyResize(
            image,
            width: maxImageSide,
            interpolation: img.Interpolation.average,
          )
        : img.copyResize(
            image,
            height: maxImageSide,
            interpolation: img.Interpolation.average,
          );
  }
  final out = Uint8List.fromList(img.encodeJpg(image, quality: imageQuality));
  if (out.length >= bytes.length) return null;
  return (bytes: out, type: 'image/jpeg');
}

Future<CompressedImage> compressImage(Uint8List bytes, String type) async {
  if (type == 'image/gif') return (bytes: bytes, type: type);
  try {
    final r = await compute(_compress, bytes);
    return r ?? (bytes: bytes, type: type);
  } catch (_) {
    return (bytes: bytes, type: type);
  }
}
