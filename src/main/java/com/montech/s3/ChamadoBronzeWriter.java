package com.montech.s3;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.montech.bd.ChamadoEvento;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Monta e envia ao bronze os eventos de chamado (ABERTO e FECHADO).
 *
 * Chave:  01-bronze/chamados/{empresa}/{aeroporto}/{token}/{data}/{chaveJira}-{EVENTO}.json
 * {data} (dd-MM-yyyy, como no restante do bronze) é a data do próprio evento (dt_inicio no
 * ABERTO, dt_fim no FECHADO), e não a do envio. Assim, reenviar o mesmo evento depois da meia-noite cai na mesma chave.
 *
 * O conteúdo também é determinístico (não tem horário de geração): reenviar o mesmo
 * evento grava exatamente o mesmo arquivo.
 */
public class ChamadoBronzeWriter {

    public enum Evento { ABERTO, FECHADO }

    private static final ZoneId FUSO = ZoneId.of("America/Sao_Paulo");
    private static final int VERSAO_SCHEMA = 1;
    // mesmo formato de {data} usado no bronze e no silver das métricas (ex: 29-11-2026)
    private static final DateTimeFormatter FORMATO_DATA = DateTimeFormatter.ofPattern("dd-MM-yyyy");

    private final S3Service s3;
    private final ObjectMapper mapper;

    public ChamadoBronzeWriter(S3Service s3, ObjectMapper mapper) {
        this.s3 = s3;
        this.mapper = mapper;
    }

    /** Monta o evento, grava no bronze e devolve a chave gravada. */
    public String enviar(ChamadoEvento chamado, Evento evento) throws JsonProcessingException {
        String chave = chave(chamado, evento);
        s3.gravarJson(chave, montarJson(chamado, evento));
        return chave;
    }

    public String chave(ChamadoEvento c, Evento evento) {
        validar(c, evento);
        LocalDateTime dataEvento = evento == Evento.FECHADO ? c.getDtFim() : c.getDtInicio();

        return String.format("01-bronze/chamados/%d/%d/%s/%s/%s-%s.json",
                c.getIdEmpresa(), c.getIdAeroporto(), c.getToken(),
                dataEvento.format(FORMATO_DATA), c.getChaveJira(), evento.name());
    }

    public String montarJson(ChamadoEvento c, Evento evento) throws JsonProcessingException {
        validar(c, evento);
        boolean fechado = evento == Evento.FECHADO;

        // O evento ABERTO sai sempre como aberto e sem dt_fim, mesmo que o chamado já tenha
        // sido fechado depois (histórico enviado atrasado): o FECHADO é um arquivo à parte.
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("versao", VERSAO_SCHEMA);
        json.put("evento", evento.name());

        json.put("chaveJira", c.getChaveJira());
        json.put("linkJira", c.getLinkJira());
        json.put("idChamado", c.getIdChamado());
        json.put("statusChamado", fechado ? "FECHADO" : "ABERTO");
        json.put("tipoChamado", c.getTipoChamado());
        json.put("titulo", c.getTitulo());
        json.put("descricao", c.getDescricao());

        json.put("idEmpresa", c.getIdEmpresa());
        json.put("idAeroporto", c.getIdAeroporto());
        json.put("codigoAeroporto", c.getCodigoAeroporto());
        json.put("nomeAeroporto", c.getNomeAeroporto());

        json.put("idServidor", c.getIdServidor());
        json.put("token", c.getToken());
        json.put("nomeServidor", c.getNomeServidor());

        json.put("idServidorComponente", c.getIdServidorComponente());
        json.put("nomeCodigo", c.getNomeCodigo());
        json.put("nomeComponente", c.getNomeComponente());
        json.put("unidadeMedida", c.getUnidadeMedida());
        json.put("valorMedido", c.getValorMedido());
        json.put("limiteAtencao", c.getLimiteAtencao());
        json.put("limiteCritico", c.getLimiteCritico());

        // horários em epoch ms (UTC), como o JSON "atual" do gold
        json.put("dtInicio", epochMs(c.getDtInicio()));
        json.put("dtFim", fechado ? epochMs(c.getDtFim()) : null);
        json.put("dtEvento", epochMs(fechado ? c.getDtFim() : c.getDtInicio()));

        return mapper.writeValueAsString(json);
    }

    private static Long epochMs(LocalDateTime dt) {
        return dt == null ? null : dt.atZone(FUSO).toInstant().toEpochMilli();
    }

    private static void validar(ChamadoEvento c, Evento evento) {
        if (c.getIdEmpresa() == null || c.getIdAeroporto() == null
                || c.getToken() == null || c.getToken().isBlank()) {
            throw new IllegalStateException("Chamado " + c.getIdChamado()
                    + " sem empresa, aeroporto ou token do servidor.");
        }
        if (c.getChaveJira() == null || c.getChaveJira().isBlank()) {
            throw new IllegalStateException("Chamado " + c.getIdChamado() + " sem chave do Jira no link.");
        }
        if (c.getDtInicio() == null) {
            throw new IllegalStateException("Chamado " + c.getIdChamado() + " sem dt_inicio.");
        }
        if (evento == Evento.FECHADO && c.getDtFim() == null) {
            throw new IllegalStateException("Chamado " + c.getIdChamado()
                    + " ainda não tem dt_fim, não dá para gerar o evento FECHADO.");
        }
    }
}