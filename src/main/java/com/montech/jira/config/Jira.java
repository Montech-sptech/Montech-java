package com.montech.jira.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.montech.jira.dto.*;

public class Jira {

    private final String baseUrl;
    private final String authHeader;
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;

    public Jira(String baseUrl, String email, String apiToken) {
        this.baseUrl = baseUrl;

        String auth = email + ":" + apiToken;
        this.authHeader = "Basic " + Base64.getEncoder().encodeToString(auth.getBytes(StandardCharsets.UTF_8));

        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(30))
                .build();

        this.objectMapper = new ObjectMapper();
    }

    // ADF (Atlassian Document Format)
    private Map<String, Object> toAdf(String text) {
        List<Map<String, Object>> paragrafos = new ArrayList<>();
        for (String linha : text.split("\n")) {
            if (linha.isBlank()) continue;
            paragrafos.add(Map.of(
                    "type", "paragraph",
                    "content", List.of(Map.of("type", "text", "text", linha))));
        }
        return Map.of("type", "doc", "version", 1, "content", paragrafos);
    }

    private void validateDate(String date) {
        try {
            LocalDate.parse(date);
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException(
                    "duedate deve estar no formato yyyy-MM-dd, recebido: " + date, e);
        }
    }

    private String sanitizeLabel(String label) {
        if (label == null || !label.matches("[A-Za-z0-9_\\-]+")) {
            throw new IllegalArgumentException(
                    "Label inválida (use apenas letras, números, '-' e '_'): " + label);
        }
        return label;
    }

    public String createIssue(String projectKey, String summary, String issueType,
                              String description, String name, String duedate,
                              List<String> labels)
            throws IOException, InterruptedException {

        ProjectDto project = new ProjectDto(projectKey);
        IssueTypeDto type = new IssueTypeDto(issueType);
        IssueFieldsDto fields = new IssueFieldsDto(project, summary, type);

        if (description != null && !description.isBlank()) {
            fields.setDescription(toAdf(description));
        }
        if (name != null && !name.isBlank()) {
            fields.setPriority(new PriorityDto(name));
        }
        if (duedate != null && !duedate.isBlank()) {
            validateDate(duedate);
            fields.setDuedate(duedate);
        }
        if (labels != null && !labels.isEmpty()) {
            labels.forEach(this::sanitizeLabel);
            fields.setLabels(labels);
        }

        IssueRequestDto issueRequest = new IssueRequestDto(fields);
        String json = objectMapper.writeValueAsString(issueRequest);

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/rest/api/3/issue"))
                .timeout(Duration.ofSeconds(60))
                .header("Authorization", authHeader)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

        int status = response.statusCode();
        if (status >= 200 && status < 300) {
            return response.body();
        }

        throw new RuntimeException("Jira request failed: " + status + " - " + response.body());
    }

    /** Atualiza os campos de um chamado existente no Jira (sem criar outra issue). */
    public void atualizarIssue(String chave, String summary, String description, String priority)
            throws IOException, InterruptedException {
        if (chave == null || !chave.matches("[A-Za-z0-9_]+-\\d+")) {
            throw new IllegalArgumentException("Chave Jira inválida: " + chave);
        }

        Map<String, Object> fields = new HashMap<>();
        fields.put("summary", summary);
        fields.put("description", toAdf(description));
        if (priority != null && !priority.isBlank()) {
            fields.put("priority", Map.of("name", priority));
        }

        String json = objectMapper.writeValueAsString(Map.of("fields", fields));
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/rest/api/3/issue/" + chave))
                .timeout(Duration.ofSeconds(60))
                .header("Authorization", authHeader)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(json))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new RuntimeException("Falha ao atualizar chamado Jira: " + response.statusCode()
                    + " - " + response.body());
        }
    }

    /** Existe algum chamado ainda não concluído com essa label? */
    public boolean existeChamadoAberto(String projectKey, String label)
            throws IOException, InterruptedException {

        if (projectKey == null || !projectKey.matches("[A-Za-z0-9_]+")) {
            throw new IllegalArgumentException("Chave de projeto inválida: " + projectKey);
        }
        sanitizeLabel(label);

        String jql = String.format(
                "project = %s AND statusCategory != Done AND labels = \"%s\"",
                projectKey, label);

        JsonNode resultado = buscarJql(jql, 1);
        return !resultado.path("issues").isEmpty();
    }

    /**
     * Recebe chaves de chamados (ex: LOGS-12) e devolve apenas as que já estão
     * concluídas (statusCategory = Done) no Jira.
     */
    public Set<String> buscarChavesFechadas(List<String> chaves)
            throws IOException, InterruptedException {
        return new HashSet<>(buscarFechadas(chaves, ZoneId.systemDefault()).keySet());
    }

    /**
     * Recebe chaves de chamados e devolve, para cada uma que já está concluída
     * (statusCategory = Done), a data de resolução registrada no Jira, convertida
     * para o fuso informado. O valor é null quando o Jira concluiu a issue sem
     * preencher a resolução: quem chama decide o que usar nesse caso.
     */
    public Map<String, LocalDateTime> buscarFechadas(List<String> chaves, ZoneId fuso)
            throws IOException, InterruptedException {

        Map<String, LocalDateTime> fechadas = new HashMap<>();

        List<String> validas = new ArrayList<>();
        for (String k : chaves) {
            if (k != null && k.matches("[A-Za-z0-9_]+-\\d+")) {
                validas.add(k);
            }
        }

        final int tamanhoLote = 50;
        for (int i = 0; i < validas.size(); i += tamanhoLote) {
            List<String> lote = validas.subList(i, Math.min(i + tamanhoLote, validas.size()));

            String jql = "key in (" + String.join(",", lote) + ") AND statusCategory = Done";
            JsonNode resultado = buscarJql(jql, tamanhoLote, "key,resolutiondate");

            for (JsonNode issue : resultado.path("issues")) {
                String resolucao = issue.path("fields").path("resolutiondate").asText(null);
                fechadas.put(issue.path("key").asText(), converterData(resolucao, fuso));
            }
        }
        return fechadas;
    }

    /** O Jira devolve algo como 2026-11-27T16:38:46.123-0300; converte para o fuso pedido. */
    private LocalDateTime converterData(String texto, ZoneId fuso) {
        if (texto == null || texto.isBlank() || "null".equals(texto)) return null;
        try {
            return OffsetDateTime.parse(texto, DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSZ"))
                    .atZoneSameInstant(fuso).toLocalDateTime();
        } catch (DateTimeParseException e1) {
            try {
                return OffsetDateTime.parse(texto).atZoneSameInstant(fuso).toLocalDateTime();
            } catch (DateTimeParseException e2) {
                return null;
            }
        }
    }

    private JsonNode buscarJql(String jql, int maxResults) throws IOException, InterruptedException {
        return buscarJql(jql, maxResults, "key");
    }

    private JsonNode buscarJql(String jql, int maxResults, String fields) throws IOException, InterruptedException {
        String url = baseUrl + "/rest/api/3/search/jql?maxResults=" + maxResults
                + "&fields=" + URLEncoder.encode(fields, StandardCharsets.UTF_8)
                + "&jql=" + URLEncoder.encode(jql, StandardCharsets.UTF_8);

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(60))
                .header("Authorization", authHeader)
                .header("Accept", "application/json")
                .GET()
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

        if (response.statusCode() != 200) {
            throw new IOException("Falha ao consultar Jira: " + response.statusCode()
                    + " - " + response.body());
        }

        return objectMapper.readTree(response.body());
    }
}