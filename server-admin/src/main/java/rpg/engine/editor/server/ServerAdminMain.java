package rpg.engine.editor.server;

import javax.swing.*;

/** Swing entry point for the graphical dedicated-server admin/console. */
public final class ServerAdminMain {
    public static void main(String[] args) {
        try { UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName()); } catch (Exception ignored) {}
        SwingUtilities.invokeLater(ServerAdminFrame::new);
    }
}