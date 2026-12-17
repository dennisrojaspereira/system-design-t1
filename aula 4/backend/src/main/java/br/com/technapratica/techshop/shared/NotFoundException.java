package br.com.technapratica.techshop.shared;

public class NotFoundException extends RuntimeException {
    public NotFoundException(String message) { super(message); }
}
