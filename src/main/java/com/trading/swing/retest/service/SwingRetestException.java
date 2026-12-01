package com.trading.swing.retest.service;

/** Own exception type for the retest strategy - a rejected gate or a failed order. */
public class SwingRetestException extends RuntimeException {
    public SwingRetestException(String message) { super(message); }
    public SwingRetestException(String message, Throwable cause) { super(message, cause); }
}