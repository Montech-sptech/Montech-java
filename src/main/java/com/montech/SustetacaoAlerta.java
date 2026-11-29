package com.montech;

import java.util.HashMap;
import java.util.Map;

/**
 * Regra de alerta sustentado: um componente só gera chamado depois de ficar acima do
 * limite por N registros (minutos) seguidos. O estado fica em memória: se o monitor
 * reiniciar, a contagem recomeça.
 *
 * Cada servidorcomponente tem dois contadores: minutos seguidos >= limite de atenção e
 * minutos seguidos >= limite crítico. Valores críticos contam nos dois.
 *
 * Regras de continuidade:
 *  - valor abaixo do limite zera o contador;
 *  - faltou pelo menos um minuto entre dois registros (passou da tolerância): zera;
 *  - registro sem medição (null) ou imputado: não conta e não zera;
 *  - registro repetido ou mais antigo que o último visto: ignorado.
 */
class SustentacaoAlerta {

    static class Resultado {
        private final MontechLogs.Severidade severidade;
        private final Double valor;
        private final int minutos;

        Resultado(MontechLogs.Severidade severidade, Double valor, int minutos) {
            this.severidade = severidade;
            this.valor = valor;
            this.minutos = minutos;
        }

        /** NORMAL enquanto não chegou ao número de minutos exigido. */
        MontechLogs.Severidade getSeveridade() { return severidade; }

        /** Último valor real (não imputado) recebido; null se nunca houve. */
        Double getValor() { return valor; }

        /** Quantos minutos seguidos nessa severidade (0 se NORMAL). */
        int getMinutos() { return minutos; }
    }

    private static class Estado {
        int minutosAtencao = 0;
        int minutosCritico = 0;
        Long ultimoAte = null;
        Double ultimoValor = null;
    }

    private final int minutosNecessarios;
    private final long toleranciaMs;
    private final Map<Integer, Estado> estados = new HashMap<>();

    SustentacaoAlerta(int minutosNecessarios, long toleranciaMs) {
        this.minutosNecessarios = Math.max(1, minutosNecessarios);
        this.toleranciaMs = toleranciaMs;
    }

    /**
     * Registra o valor de um minuto e devolve a situação atual do componente.
     *
     * @param ate horário do registro (epoch ms)
     */
    Resultado registrar(int idServidorComponente, long ate, Double valor, boolean imputado,
                        Double limiteAtencao, Double limiteCritico) {
        Estado e = estados.computeIfAbsent(idServidorComponente, k -> new Estado());

        if (e.ultimoAte != null && ate <= e.ultimoAte) {
            return resultado(e);
        }
        if (e.ultimoAte != null && ate - e.ultimoAte > toleranciaMs) {
            e.minutosAtencao = 0;
            e.minutosCritico = 0;
        }
        e.ultimoAte = ate;

        if (valor == null || imputado) {
            return resultado(e);
        }

        e.ultimoValor = valor;
        boolean critico = limiteCritico != null && valor >= limiteCritico;
        boolean atencao = critico || (limiteAtencao != null && valor >= limiteAtencao);

        e.minutosCritico = critico ? e.minutosCritico + 1 : 0;
        e.minutosAtencao = atencao ? e.minutosAtencao + 1 : 0;

        return resultado(e);
    }

    private Resultado resultado(Estado e) {
        if (e.minutosCritico >= minutosNecessarios) {
            return new Resultado(MontechLogs.Severidade.CRITICO, e.ultimoValor, e.minutosCritico);
        }
        if (e.minutosAtencao >= minutosNecessarios) {
            return new Resultado(MontechLogs.Severidade.ATENCAO, e.ultimoValor, e.minutosAtencao);
        }
        return new Resultado(MontechLogs.Severidade.NORMAL, e.ultimoValor, 0);
    }
}
