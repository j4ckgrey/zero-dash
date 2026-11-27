// A Dash pane we draw ourselves with Canvas (MediaPanel, WidgetPanel) instead of an app's screen.
import android.graphics.Bitmap;

interface CanvasPane {
    void resize(int width, int height, float density);
    /** action 0 down, 1 up, 2 move; panel coordinates. */
    void touch(int action, float x, float y);
    Bitmap bitmap();
    /** true once after every redraw: the texture needs the new pixels. */
    boolean takeDirty();
    /** Advance the panel's own motion by dt (ms) once per rendered frame; true while it moves. */
    boolean tick(float dtMs);
}
