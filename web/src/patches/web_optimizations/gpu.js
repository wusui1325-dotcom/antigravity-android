/**
 * patches/web_optimizations/gpu.js - GPU-accelerate scroll/animation surfaces,
 * isolate layout for long chat/artifact lists, and apply content-visibility
 * virtualization for smoother Android WebView rendering.
 */
function installGpu(doc) {
  try {
    if (!doc.querySelector('style[data-agy="gpu-acceleration"]')) {
      var gpu = doc.createElement('style');
      gpu.setAttribute('data-agy', 'gpu-acceleration');
      // Promote ONLY the real scroll containers. Never inline <code>/<pre>:
      // per-element layers explode on Mali/Adreno and saturate RenderThread.
      // Use content-visibility: auto on offscreen message rows/items so long
      // conversations skip layout/paint work outside the viewport.
      gpu.textContent =
        'main, [data-testid="chat-container"], .scrollable {' +
        ' transform: translateZ(0);' +
        ' will-change: scroll-position;' +
        ' -webkit-overflow-scrolling: touch; }' +
        '[role="listitem"], .message-row, .artifact-viewer {' +
        ' contain: layout style;' +
        ' content-visibility: auto;' +
        ' contain-intrinsic-size: auto 96px; }' +
        '*{ -webkit-tap-highlight-color: transparent; }';
      (doc.head || doc.documentElement).appendChild(gpu);
    }
  } catch (e) {}
}
