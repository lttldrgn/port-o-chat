/*
 * To change this template, choose Tools | Templates
 * and open the template in the editor.
 */
package com.lttldrgn.portochat.server;

import java.awt.FlowLayout;
import java.awt.event.ActionEvent;
import java.awt.event.ActionListener;
import java.util.ResourceBundle;
import javax.swing.JButton;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.WindowConstants;

import com.lttldrgn.portochat.common.Settings;

/**
 *
 * @author Brandon
 */
public class ServerLauncherGUI extends JFrame implements ActionListener {
    private static final int MAX_PORT = 65535;
    private final ResourceBundle messages = ResourceBundle.getBundle("portochat/resource/MessagesBundle", java.util.Locale.getDefault());
    private final Server server;
    private final JButton stopStartButton = new JButton(messages.getString("ServerLauncherGUI.button.StartServer"));
    private final JTextField portEntryField = new JTextField(5);
    // TODO: Show console with server output
    private final JTextArea console = new JTextArea();
    //private PrintStream out = new PrintStream();
    private boolean running = false;
    
    private ServerLauncherGUI() {
        super();
        setTitle(messages.getString("ServerLauncherGUI.title.Server"));
        server = new Server();
    }
    
    private void init() {
        setLayout(new FlowLayout());
        add(new JLabel(messages.getString("ServerLauncherGUI.msg.Port")));
        portEntryField.setText(Integer.toString(Settings.DEFAULT_SERVER_PORT));
        add(portEntryField);
        add(stopStartButton);
        stopStartButton.addActionListener(this);
        pack();
    }
    
    public static ServerLauncherGUI getServerLauncherGUI() {
        ServerLauncherGUI gui = new ServerLauncherGUI();
        gui.init();
        return gui;
    }
    
    private boolean start(int port) {
        return server.bind(port);
    }
    
    public static void main(String[] args) {
       ServerLauncherGUI gui = getServerLauncherGUI();
       gui.setDefaultCloseOperation(WindowConstants.EXIT_ON_CLOSE);
       gui.setVisible(true);
       System.out.println("Server Launched");
    }

    @Override
    public void actionPerformed(ActionEvent e) {
        if (e.getSource().equals(stopStartButton)) {
            if (running) {
                System.out.println("Shutting down server.");
                server.shutdown();
                running = false;
                portEntryField.setEnabled(true);
                stopStartButton.setText(messages.getString("ServerLauncherGUI.button.StartServer"));
            } else {
                int port;
                try {
                    port = Integer.parseInt(portEntryField.getText());
                } catch (NumberFormatException nfe) {
                    port = -1;
                }
                if (port < 1 || port > MAX_PORT) {
                    JOptionPane.showMessageDialog(this, messages.getString("ServerLauncherGUI.msg.InvalidPort"));
                } else if (start(port)) {
                    running = true;
                    portEntryField.setEnabled(false);
                    stopStartButton.setText(messages.getString("ServerLauncherGUI.button.StopServer"));
                } else {
                    JOptionPane.showMessageDialog(this, messages.getString("ServerLauncherGUI.msg.CouldNotStartServer"));
                }
            }
        }
    }
}
