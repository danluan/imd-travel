package br.ufrn.imd.imdtravel.client;

import java.net.ConnectException;
import java.net.http.HttpConnectTimeoutException;

/** Distingue a falha em que a requisição com certeza não saiu da falha ambígua. */
public final class ConnectionFailures {

    private ConnectionFailures() {}

    /** Conexão recusada ou timeout de conexão: o serviço não recebeu nada. */
    public static boolean requestNeverSent(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof ConnectException || t instanceof HttpConnectTimeoutException) {
                return true;
            }
        }
        return false;
    }
}
