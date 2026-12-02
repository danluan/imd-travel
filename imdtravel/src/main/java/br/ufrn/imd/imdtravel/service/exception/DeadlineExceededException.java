package br.ufrn.imd.imdtravel.service.exception;

public class DeadlineExceededException extends RuntimeException {
    public DeadlineExceededException(String motivo) {
        super("Prazo da compra esgotado: " + motivo);
    }
}