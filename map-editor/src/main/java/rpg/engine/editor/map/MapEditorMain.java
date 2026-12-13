package rpg.engine.editor.map;

import javax.swing.SwingUtilities;
import javax.swing.UIManager;

/** Entry point for the desktop map editor. */
public final class MapEditorMain {
    public static void main(String[] args) {
        try { UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName()); } catch (Exception ignored) {}
        SwingUtilities.invokeLater(() -> new EditorFrame().setVisible(true));
    }
}