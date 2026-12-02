package br.ufrn.imd.imdtravel.service.exception;

/** O /sell pode ter chegado ao AirlinesHub e nenhuma resposta voltou: não se sabe se vendeu. */
public class SaleUncertainException extends RuntimeException {
    public SaleUncertainException(String flight, String day, Throwable cause) {
        super("Venda incerta: " + flight + " em " + day, cause);
    }
}