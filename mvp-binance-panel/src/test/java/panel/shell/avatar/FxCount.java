package panel.shell.avatar;

import javafx.scene.Node;
import javafx.scene.Parent;

/** Test helper: number of nodes in a scene-graph subtree (used to prove that animations create no per-event nodes). */
final class FxCount {
    private FxCount() {
    }

    static int count(Node n) {
        int c = 1;
        if (n instanceof Parent p) {
            for (Node k : p.getChildrenUnmodifiable()) {
                c += count(k);
            }
        }
        return c;
    }
}
