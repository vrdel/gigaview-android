package org.gigaview.android;

import android.graphics.Bitmap;

/** A decoded block plus its sampled-source origin. Gutters are clipped at draw time. */
final class TileBitmap {
    final Bitmap bitmap;
    final Scene.Patch patch;
    /** Null for complete blocks; otherwise only these sampled-source rectangles are valid. */
    final Scene.Box[] coverage;
    TileBitmap(Bitmap bitmap,Scene.Patch patch) { this(bitmap,patch,null); }
    TileBitmap(Bitmap bitmap,Scene.Patch patch,Scene.Box[] coverage) { this.bitmap=bitmap; this.patch=patch; this.coverage=coverage; }
    long bytes() { return bitmap.getAllocationByteCount(); }
}
