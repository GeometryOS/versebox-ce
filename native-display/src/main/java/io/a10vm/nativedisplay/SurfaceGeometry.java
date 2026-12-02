package io.a10vm.nativedisplay;

/** Fits a guest framebuffer into the host view without changing its aspect ratio. */
public final class SurfaceGeometry {
    private SurfaceGeometry() {}

    /**
     * Returns {width, height} for the host view. Guest dimensions of zero or less mean the
     * session is not attached yet, so the view keeps the full available area instead of
     * guessing from the compiled default mode.
     */
    public static int[] fit(int guestWidth, int guestHeight, int availableWidth, int availableHeight) {
        if (guestWidth <= 0 || guestHeight <= 0 || availableWidth <= 0 || availableHeight <= 0)
            return new int[] {Math.max(0, availableWidth), Math.max(0, availableHeight)};
        long scaledWidth = (long) availableWidth * guestHeight;
        long scaledHeight = (long) availableHeight * guestWidth;
        if (scaledWidth > scaledHeight)
            return new int[] {(int) ((long) availableHeight * guestWidth / guestHeight), availableHeight};
        return new int[] {availableWidth, (int) ((long) availableWidth * guestHeight / guestWidth)};
    }
}
