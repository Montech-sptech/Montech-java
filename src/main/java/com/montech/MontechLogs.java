package com.montech;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.montech.bd.*;
import com.montech.jira.config.Jira;
import com.montech.s3.ChamadoBronzeWriter;
import com.montech.s3.LeituraAlerta;
import com.montech.s3.S3Provider;
import com.montech.s3.S3Service;
import io.github.cdimascio.dotenv.Dotenv;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;

public class MontechLogs {

    private static final Dotenv dotenv = Dotenv.configure().ignoreIfMissing().load();

    private static final String BUCKET = dotenv.get("MONTECH_BUCKET");
    private static String PROJETO_JIRA = "LOGS";
    private static ZoneId FUSO = ZoneId.of("America/Sao_Paulo");

    // Quantos registros (minutos) seguidos acima do limite são necessários para abrir o chamado
    private static final int MINUTOS_PARA_ALERTAR = lerInteiro("MINUTOS_PARA_ALERTAR", 5);
    // Idade máxima (em minutos) do registro do java-alertas; acima disso o dado é considerado velho
    private static final int IDADE_MAXIMA_DADO_MIN = lerInteiro("IDADE_MAXIMA_DADO_MIN", 5);
    // Entre dois registros consecutivos (1 por minuto), passar disso significa que faltou um minuto
    private static final long TOLERANCIA_ENTRE_REGISTROS_MS = 90_000L;

    private static final SustentacaoAlerta SUSTENTACAO =
            new SustentacaoAlerta(MINUTOS_PARA_ALERTAR, TOLERANCIA_ENTRE_REGISTROS_MS);

    // Horário (ate) do último registro processado de cada servidor, por token
    private static final Map<String, Long> ULTIMO_ATE = new HashMap<>();

    // Quando (relógio da máquina) chegou o último registro novo de cada servidor, por token
    private static final Map<String, Long> ULTIMA_NOVIDADE = new HashMap<>();

    // Quando cada aviso periódico foi impresso pela última vez (chave: token + ":" + tipo)
    private static final Map<String, Long> ULTIMO_AVISO = new HashMap<>();

    // Se o mesmo registro continuar sendo lido por este tempo, avisa que não há dado novo
    // e repete o aviso a cada intervalo igual, até chegar um registro novo
    private static final long AVISO_SEM_NOVIDADE_MS = 120_000L;

    // LOG_DETALHADO=true no .env mostra também as linhas de rotina do ciclo (a cada 10 s)
    private static final boolean LOG_DETALHADO = lerBooleano("LOG_DETALHADO", false);

    // Campos que não vêm no java-alertas: avisa uma única vez para não repetir a cada ciclo
    private static final Set<String> SEM_CAMPO_AVISADOS = new HashSet<>();

    enum Severidade { NORMAL, ATENCAO, CRITICO }

    static class Alerta {
        private LimiteComponente componente;
        private Severidade severidade;
        private Double valor;
        private String label;
        private int minutos;
        private long ate;

        Alerta(LimiteComponente componente, Severidade severidade, Double valor, String label,
               int minutos, long ate) {
            this.componente = componente;
            this.severidade = severidade;
            this.valor = valor;
            this.label = label;
            this.minutos = minutos;
            this.ate = ate;
        }

        LimiteComponente getComponente() { return componente; }
        Severidade getSeveridade() { return severidade; }
        Double getValor() { return valor; }
        String getLabel() { return label; }
        int getMinutos() { return minutos; }
        long getAte() { return ate; }
    }

    private static long INTERVALO_MS = 10000L;

    // Quantos eventos pendentes são enviados ao bronze por ciclo (evita rajada no histórico)
    private static final int LIMITE_ENVIO_POR_CICLO = 50;

    public static void main(String[] args) {
        MontechDao dao = new MontechDao(new ConexaoBanco().getJdbcTemplate());
        S3Service s3 = new S3Service(new S3Provider().getS3Client(), BUCKET);
        ObjectMapper mapper = new ObjectMapper();
        ChamadoBronzeWriter writer = new ChamadoBronzeWriter(s3, mapper);

        System.out.println("Monitor iniciado.");

        while (true) {
            long inicio = System.currentTimeMillis();

            try {
                executarCiclo(dao, s3, mapper, writer);
            } catch (Exception e) {
                System.err.println("Falha no ciclo: " + e.getMessage());
            }

            long restante = INTERVALO_MS - (System.currentTimeMillis() - inicio);
            if (restante > 0) {
                try {
                    Thread.sleep(restante);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    System.out.println("Monitor encerrado.");
                    return;
                }
            }
        }
    }

    private static void executarCiclo(MontechDao dao, S3Service s3, ObjectMapper mapper,
                                      ChamadoBronzeWriter writer) {
        // Caches recriados a cada ciclo, para pegar mudanças de URL, e-mail ou token do Jira no banco
        Map<Integer, Aeroporto> aeroportos = new HashMap<>();
        Map<Integer, Jira> jiras = new HashMap<>();

        LocalDateTime agora = LocalDateTime.now(FUSO);

        int totalAbertos = 0;
        int totalFechados = 0;

        detalhe("\n===== Ciclo iniciado em " + agora + " =====");

        // 1) Primeiro registra os chamados que foram fechados no Jira
        try {
            totalFechados = verificarChamadosFechados(dao, aeroportos, jiras, agora);
        } catch (Exception e) {
            System.err.println("Falha ao verificar chamados fechados: " + e.getMessage());
        }

        // 2) Depois avalia os servidores e abre novos chamados
        detalhe("Buscando servidores ativos no banco de dados...");
        List<ServidorMonitorado> servidores = dao.listarServidoresAtivos();
        detalhe(servidores.size() + " servidor(es) ativo(s) para analisar.");

        for (ServidorMonitorado srv : servidores) {
            String nome = "[" + srv.getNomeServidor() + "] ";

            // erro em um servidor não pode parar os demais
            try {
                String chave = String.format("03-gold/java-alertas/%s.json", srv.getToken());

                detalhe(nome + "Lendo o java-alertas no S3: " + chave);

                String conteudo;
                try {
                    conteudo = s3.lerTexto(chave);
                } catch (NoSuchKeyException e) {
                    avisarPeriodico(srv.getToken() + ":sem-arquivo",
                            nome + "Sem java-alertas para este servidor, nada para analisar.");
                    continue;
                }

                LeituraAlerta leitura = LeituraAlerta.de(mapper, conteudo);

                // o arquivo é lido a cada 10 s, mas só muda a cada minuto: cada registro é processado uma vez
                Long ultimoAte = ULTIMO_ATE.get(srv.getToken());
                if (ultimoAte != null && leitura.getAte() <= ultimoAte) {
                    // só avisa quando o arquivo está parado há tempo suficiente (coletor ou ETL parados)
                    long agoraMs = System.currentTimeMillis();
                    long semNovidadeMs = agoraMs - ULTIMA_NOVIDADE.getOrDefault(srv.getToken(), agoraMs);
                    if (semNovidadeMs >= AVISO_SEM_NOVIDADE_MS) {
                        avisarPeriodico(srv.getToken() + ":parado",
                                nome + "Sem registro novo há " + (semNovidadeMs / 60000L)
                                        + " min (último registro de " + horaLocal(leitura.getAte()) + ").");
                    }
                    continue;
                }

                // coletor parado ou ETL atrasada: não avalia dado velho
                long idadeMin = (Instant.now().toEpochMilli() - leitura.getAte()) / 60000L;
                if (idadeMin > IDADE_MAXIMA_DADO_MIN) {
                    avisarPeriodico(srv.getToken() + ":velho",
                            nome + "Registro de " + horaLocal(leitura.getAte()) + " com "
                                    + idadeMin + " min (máximo de " + IDADE_MAXIMA_DADO_MIN
                                    + " min): dado velho ignorado.");
                    continue;
                }
                ULTIMO_ATE.put(srv.getToken(), leitura.getAte());

                // chegou registro novo: zera o controle dos avisos de arquivo parado
                ULTIMA_NOVIDADE.put(srv.getToken(), System.currentTimeMillis());
                ULTIMO_AVISO.remove(srv.getToken() + ":parado");
                ULTIMO_AVISO.remove(srv.getToken() + ":velho");
                ULTIMO_AVISO.remove(srv.getToken() + ":sem-arquivo");

                System.out.println(nome + "Registro novo de " + horaLocal(leitura.getAte()) + " ("
                        + leitura.getLeituras() + " leitura(s)"
                        + (leitura.isParcial() ? ", minuto parcial" : "") + ").");

                System.out.println(nome + "Buscando limites dos componentes no banco de dados...");
                List<LimiteComponente> limites = dao.listarLimites(srv.getIdServidor());

                System.out.println(nome + "Comparando " + limites.size() + " componente(s) com os limites...");
                List<Alerta> alertas = avaliar(srv, limites, leitura);
                if (alertas.isEmpty()) {
                    System.out.println(nome + "Nenhum componente acima do limite por " + MINUTOS_PARA_ALERTAR
                            + " minuto(s) seguido(s), nada para cadastrar.");
                    continue;
                }
                System.out.println(nome + alertas.size() + " componente(s) acima do limite por "
                        + MINUTOS_PARA_ALERTAR + " minuto(s) ou mais.");

                Aeroporto aero = obterAeroporto(dao, aeroportos, srv.getFkAeroporto());
                Jira jira = obterJira(dao, aeroportos, jiras, srv.getFkAeroporto());

                totalAbertos += abrirChamados(dao, mapper, jira, srv, aero, alertas, agora);

            } catch (Exception e) {
                System.err.println(nome + "falha: " + e.getMessage());
            }
        }

        // 3) Por último, envia ao bronze os eventos ainda não enviados (inclui os deste ciclo)
        int[] enviados = enviarPendentesBronze(dao, writer);

        if (totalAbertos == 0 && totalFechados == 0 && enviados[0] == 0 && enviados[1] == 0) {
            detalhe("Nada para cadastrar ou atualizar neste ciclo.");
        } else {
            System.out.println("Resumo do ciclo: " + totalAbertos + " chamado(s) aberto(s), "
                    + totalFechados + " chamado(s) fechado(s), "
                    + enviados[0] + " evento(s) ABERTO e " + enviados[1]
                    + " evento(s) FECHADO enviado(s) ao bronze.");
        }
        detalhe("===== Ciclo finalizado =====");
    }

    // ---------------------------------------------------------------
    // Caches
    // ---------------------------------------------------------------

    private static Aeroporto obterAeroporto(MontechDao dao, Map<Integer, Aeroporto> aeroportos, Integer idAeroporto) {
        return aeroportos.computeIfAbsent(idAeroporto, dao::buscarAeroportoId);
    }

    private static Jira obterJira(MontechDao dao, Map<Integer, Aeroporto> aeroportos,
                                  Map<Integer, Jira> jiras, Integer idAeroporto) {
        Aeroporto aero = obterAeroporto(dao, aeroportos, idAeroporto);
        return jiras.computeIfAbsent(idAeroporto,
                id -> new Jira(aero.getUrlJira(), aero.getEmailJira(), aero.getTokenJira()));
    }

    // ---------------------------------------------------------------
    // Chamados fechados
    // ---------------------------------------------------------------

    /** Retorna quantos chamados foram fechados (dt_fim registrada) neste ciclo. */
    private static int verificarChamadosFechados(MontechDao dao, Map<Integer, Aeroporto> aeroportos,
                                                 Map<Integer, Jira> jiras, LocalDateTime agora) {
        detalhe("Verificando no banco de dados se há chamados em aberto...");
        List<ChamadoAberto> abertos = dao.listarChamadosAbertos();

        if (abertos.isEmpty()) {
            detalhe("Nenhum chamado em aberto no banco, nada para verificar no Jira.");
            return 0;
        }
        detalhe(abertos.size() + " chamado(s) em aberto no banco.");

        // agrupa por aeroporto (cada aeroporto tem seu Jira) e consulta uma vez por aeroporto
        Map<Integer, List<ChamadoAberto>> porAeroporto = new HashMap<>();
        for (ChamadoAberto c : abertos) {
            porAeroporto.computeIfAbsent(c.getFkAeroporto(), k -> new ArrayList<>()).add(c);
        }

        int fechados = 0;

        for (Map.Entry<Integer, List<ChamadoAberto>> entry : porAeroporto.entrySet()) {
            try {
                Jira jira = obterJira(dao, aeroportos, jiras, entry.getKey());

                Map<String, ChamadoAberto> porChave = new HashMap<>();
                for (ChamadoAberto c : entry.getValue()) {
                    if (c.getChaveJira() != null) {
                        porChave.put(c.getChaveJira(), c);
                    }
                }

                detalhe("Verificando no Jira (aeroporto " + entry.getKey() + ") se algum dos "
                        + porChave.size() + " chamado(s) foi fechado...");

                Map<String, LocalDateTime> fechadas =
                        jira.buscarFechadas(new ArrayList<>(porChave.keySet()), FUSO);

                if (fechadas.isEmpty()) {
                    detalhe("Nenhum chamado fechado no Jira (aeroporto " + entry.getKey() + ").");
                    continue;
                }

                for (Map.Entry<String, LocalDateTime> fechada : fechadas.entrySet()) {
                    String chave = fechada.getKey();
                    ChamadoAberto c = porChave.get(chave);
                    if (c == null) continue;

                    // dt_fim = momento da resolução no Jira; se o Jira não informou, usa o horário atual
                    LocalDateTime dtFim = fechada.getValue() != null ? fechada.getValue() : agora;

                    System.out.println("Chamado " + chave + " está fechado no Jira. "
                            + "Atualizando dt_fim no banco de dados...");
                    dao.fecharChamado(c.getIdChamado(), dtFim);
                    System.out.println("Chamado " + chave + " atualizado como FECHADO (" + c.getTitulo() + ")");
                    fechados++;
                }
            } catch (Exception e) {
                System.err.println("Falha ao verificar chamados fechados do aeroporto "
                        + entry.getKey() + ": " + e.getMessage());
            }
        }
        return fechados;
    }

    // ---------------------------------------------------------------
    // Envio dos eventos de chamado ao bronze
    // ---------------------------------------------------------------

    /**
     * Envia ao bronze os eventos que ainda não foram enviados: primeiro os ABERTO,
     * depois os FECHADO (que só são listados depois de o ABERTO ter sido enviado).
     * Falha em um chamado não impede os outros, e o que falhar é tentado de novo
     * no próximo ciclo. Retorna {abertos enviados, fechados enviados}.
     */
    private static int[] enviarPendentesBronze(MontechDao dao, ChamadoBronzeWriter writer) {
        int abertos = 0;
        int fechados = 0;

        try {
            for (ChamadoEvento c : dao.listarPendentesBronzeAberto(LIMITE_ENVIO_POR_CICLO)) {
                try {
                    String chave = writer.enviar(c, ChamadoBronzeWriter.Evento.ABERTO);
                    dao.marcarEnviadoBronzeAberto(c.getIdChamado(), LocalDateTime.now(FUSO));
                    System.out.println("Evento ABERTO de " + c.getChaveJira() + " enviado ao bronze: " + chave);
                    abertos++;
                } catch (Exception e) {
                    System.err.println("Falha ao enviar o evento ABERTO de " + c.getChaveJira()
                            + " ao bronze (será tentado de novo): " + e.getMessage());
                }
            }

            for (ChamadoEvento c : dao.listarPendentesBronzeFechado(LIMITE_ENVIO_POR_CICLO)) {
                try {
                    String chave = writer.enviar(c, ChamadoBronzeWriter.Evento.FECHADO);
                    dao.marcarEnviadoBronzeFechado(c.getIdChamado(), LocalDateTime.now(FUSO));
                    System.out.println("Evento FECHADO de " + c.getChaveJira() + " enviado ao bronze: " + chave);
                    fechados++;
                } catch (Exception e) {
                    System.err.println("Falha ao enviar o evento FECHADO de " + c.getChaveJira()
                            + " ao bronze (será tentado de novo): " + e.getMessage());
                }
            }
        } catch (Exception e) {
            System.err.println("Falha ao consultar os envios pendentes ao bronze: " + e.getMessage());
        }

        return new int[]{abertos, fechados};
    }

    // ---------------------------------------------------------------
    // Avaliação dos registros
    // ---------------------------------------------------------------

    private static List<Alerta> avaliar(ServidorMonitorado srv, List<LimiteComponente> limites,
                                        LeituraAlerta leitura) {
        List<Alerta> alertas = new ArrayList<>();

        for (LimiteComponente lim : limites) {
            String campo = LeituraAlerta.campoDoComponente(lim.getNomeCodigo());
            if (!leitura.temCampo(campo)) {
                if (SEM_CAMPO_AVISADOS.add(srv.getIdServidor() + ":" + campo)) {
                    System.err.println("[" + srv.getNomeServidor() + "] Componente " + lim.getNomeCodigo()
                            + " (campo " + campo + ") não vem no java-alertas, será ignorado.");
                }
                continue;
            }

            SustentacaoAlerta.Resultado r = SUSTENTACAO.registrar(
                    lim.getIdServidorComponente(), leitura.getAte(), leitura.valor(campo),
                    leitura.foiImputado(campo), lim.getLimiteAtencao(), lim.getLimiteCritico());

            Severidade sev = r.getSeveridade();
            if (sev == Severidade.NORMAL) continue;

            // UMA label por chamado: identifica servidor + componente + severidade
            // ex: srv-1-usocpu_geral-critico
            String label = "srv-" + srv.getIdServidor() + "-"
                    + lim.getNomeCodigo().toLowerCase().replaceAll("[^a-z0-9_]", "-");

            alertas.add(new Alerta(lim, sev, r.getValor(), label, r.getMinutos(), leitura.getAte()));
        }
        return alertas;
    }

    // ---------------------------------------------------------------
    // Abertura de chamados (1 por componente)
    // ---------------------------------------------------------------

    /** Retorna quantos chamados foram realmente abertos. */
    private static int abrirChamados(MontechDao dao, ObjectMapper mapper, Jira jira,
                                     ServidorMonitorado srv, Aeroporto aero,
                                     List<Alerta> alertas, LocalDateTime agora) {
        int abertos = 0;
        for (Alerta a : alertas) {
            // erro em um componente não impede os outros chamados do mesmo servidor
            try {
                if (abrirChamado(dao, mapper, jira, srv, aero, a, agora)) {
                    abertos++;
                }
            } catch (Exception e) {
                System.err.println("[" + srv.getNomeServidor() + "] falha ao abrir chamado de "
                        + a.getComponente().getNomeComponente() + ": " + e.getMessage());
            }
        }

        if (abertos == 0) {
            System.out.println("[" + srv.getNomeServidor() + "] Todos os chamados já existiam, "
                    + "nada para cadastrar.");
        }
        return abertos;
    }

    /** Retorna true se abriu um chamado novo, false se já existia. */
    private static boolean abrirChamado(MontechDao dao, ObjectMapper mapper, Jira jira,
                                        ServidorMonitorado srv, Aeroporto aero,
                                        Alerta a, LocalDateTime agora) throws Exception {

        LimiteComponente c = a.getComponente();
        boolean critico = a.getSeveridade() == Severidade.CRITICO;
        String status = a.getSeveridade().name(); // ATENCAO ou CRITICO (valores do ENUM da tabela chamado)
        String nome = "[" + srv.getNomeServidor() + "] ";
        String componente = c.getNomeComponente() + " (" + status + ")";

        DateTimeFormatter hhmm = DateTimeFormatter.ofPattern("HH:mm");

        String limites = String.format("atenção >= %s | crítico >= %s", c.getLimiteAtencao(), c.getLimiteCritico());

        StringBuilder desc = new StringBuilder();
        desc.append("Servidor: ").append(srv.getNomeServidor())
                .append(" (").append(srv.getToken()).append(")\n");
        desc.append("Aeroporto: ").append(aero.getNome())
                .append(" (").append(aero.getCodigoAeroporto()).append(")\n");
        desc.append("Acima do limite há ").append(a.getMinutos())
                .append(" minuto(s) seguido(s). Último registro às ")
                .append(Instant.ofEpochMilli(a.getAte()).atZone(FUSO).format(hhmm))
                .append(" de ").append(agora.toLocalDate()).append("\n");
        desc.append(critico ? "COMPONENTE EM ESTADO CRÍTICO:\n" : "COMPONENTE EM ATENÇÃO:\n");
        desc.append(String.format("- %s: %.2f %s (%s)\n",
                c.getNomeComponente(), a.getValor(), nvl(c.getUnidadeMedida()), limites));

        String titulo = String.format("%s - %s no servidor %s do aeroporto: %s",
                critico ? "Alerta crítico" : "Atenção",
                c.getNomeComponente(), srv.getNomeServidor(), aero.getNome());

        // Um chamado aberto por servidor + componente, independentemente da criticidade.
        ChamadoAberto atual = dao.buscarChamadoAbertoPorComponente(c.getIdServidorComponente());
        if (atual != null) {
            String criticidadeAtual = atual.getTipoChamado();
            if ("ATENCAO".equals(criticidadeAtual) && critico) {
                System.out.println(nome + "Chamado " + atual.getChaveJira()
                        + " será atualizado de ATENÇÃO para CRÍTICO.");

                String tituloAtualizado = "Alerta crítico - " + c.getNomeComponente()
                        + " no servidor " + srv.getNomeServidor() + " do aeroporto: " + aero.getNome();
                String descricaoAtualizada = desc.toString();

                jira.atualizarIssue(atual.getChaveJira(), tituloAtualizado,
                        descricaoAtualizada, "High");
                String descricaoBancoAtualizada = String.format(
                        "%s: %.2f %s (%s) - servidor %s",
                        c.getNomeComponente(), a.getValor(), nvl(c.getUnidadeMedida()),
                        limites, srv.getNomeServidor());
                dao.atualizarChamadoAberto(atual.getIdChamado(),
                        limitar(tituloAtualizado, 200), limitar(descricaoBancoAtualizada, 255),
                        "CRITICO", a.getValor());
                System.out.println(nome + "Chamado " + atual.getChaveJira()
                        + " atualizado para CRÍTICO.");
            } else {
                System.out.println(nome + "Já existe chamado " + atual.getChaveJira()
                        + " aberto para este componente (" + criticidadeAtual
                        + "). Nenhuma alteração necessária.");
            }
            return false;
        }

        System.out.println(nome + "Verificando no Jira se já existe chamado aberto de " + componente + "...");
        if (jira.existeChamadoAberto(PROJETO_JIRA, a.getLabel())) {
            System.out.println(nome + "Já existe chamado em aberto no Jira para este componente.");
            return false;
        }

        List<String> labels = new ArrayList<>();
        labels.add(a.getLabel());

        System.out.println(nome + "Abrindo chamado no Jira para " + componente + "...");
        String resposta = jira.createIssue(
                PROJETO_JIRA,
                titulo,
                "Bug",
                desc.toString(),
                critico ? "High" : "Medium",
                agora.toLocalDate().toString(),
                labels);

        String chaveJira = mapper.readTree(resposta).path("key").asText();
        String linkJira = semBarraFinal(aero.getUrlJira()) + "/browse/" + chaveJira;
        System.out.println(nome + "Chamado " + chaveJira + " criado no Jira.");

        // descricao do banco é VARCHAR(255) e titulo VARCHAR(200)
        String descricaoBanco = String.format("%s: %.2f %s (%s) - servidor %s",
                c.getNomeComponente(), a.getValor(), nvl(c.getUnidadeMedida()), limites, srv.getNomeServidor());

        System.out.println(nome + "Cadastrando chamado " + chaveJira + " no banco de dados...");
        int idChamado = dao.inserirChamado(
                limitar(titulo, 200),
                limitar(descricaoBanco, 255),
                status,
                linkJira,
                agora,
                c.getIdServidorComponente(),
                a.getValor());

        System.out.println(nome + "Chamado " + chaveJira + " (id " + idChamado + ") cadastrado: "
                + c.getNomeComponente() + " em " + (critico ? "CRÍTICO" : "ATENÇÃO")
                + " (" + String.format("%.2f", a.getValor()) + " " + nvl(c.getUnidadeMedida()) + ")");
        return true;
    }

    private static String nvl(String s) { return s == null ? "" : s; }

    /** Linha de rotina: só aparece com LOG_DETALHADO=true. */
    private static void detalhe(String mensagem) {
        if (LOG_DETALHADO) {
            System.out.println(mensagem);
        }
    }

    /** Imprime a mensagem na primeira vez e depois no máximo uma vez a cada AVISO_SEM_NOVIDADE_MS. */
    private static void avisarPeriodico(String chave, String mensagem) {
        long agoraMs = System.currentTimeMillis();
        Long ultimo = ULTIMO_AVISO.get(chave);
        if (ultimo == null || agoraMs - ultimo >= AVISO_SEM_NOVIDADE_MS) {
            System.out.println(mensagem);
            ULTIMO_AVISO.put(chave, agoraMs);
        }
    }

    private static boolean lerBooleano(String chave, boolean padrao) {
        String valor = dotenv.get(chave);
        return (valor == null || valor.isBlank()) ? padrao : Boolean.parseBoolean(valor.trim());
    }

    private static String horaLocal(long epochMs) {
        return Instant.ofEpochMilli(epochMs).atZone(FUSO).format(DateTimeFormatter.ofPattern("HH:mm:ss"));
    }

    private static int lerInteiro(String chave, int padrao) {
        try {
            String valor = dotenv.get(chave);
            return (valor == null || valor.isBlank()) ? padrao : Integer.parseInt(valor.trim());
        } catch (NumberFormatException e) {
            System.err.println("Valor inválido em " + chave + ", usando " + padrao + ".");
            return padrao;
        }
    }

    private static String limitar(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static String semBarraFinal(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }
}