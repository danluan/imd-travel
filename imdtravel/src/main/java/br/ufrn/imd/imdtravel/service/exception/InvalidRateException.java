package br.ufrn.imd.imdtravel.service.exception;

public class InvalidRateException extends RuntimeException {
    public InvalidRateException(String motivo) {
        super("Taxa de câmbio inválida: " + motivo);
    }
}