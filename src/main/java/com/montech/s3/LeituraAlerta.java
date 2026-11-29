package com.montech.s3;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;

/**
 * Registro do último minuto de um servidor, lido de 03-gold/java-alertas/{token}.json.
 *
 * Exemplo do arquivo:
 * {"versao":1,"token":"...","ate":1795965590000,"leituras":6,"parcial":false,
 *  "valores":{"UsoRAM":83.35,"Disco_Read_MB_s":null},"imputados":["UsoRAM"]}
 *
 * Em "valores", uma chave com null significa "a coluna existe mas sem medição neste minuto";
 * uma chave ausente significa que o componente não vem no arquivo desse servidor.
 */
public class LeituraAlerta {

    /**
     * Os componentes de contador acumulado (bytes) chegam no arquivo como taxa em MB/s.
     * O nomeCodigo do banco continua sendo o da coluna coletada, então o mapeamento fica aqui.
     * Os demais componentes usam o mesmo nome nos dois lados.
     */
    private static final Map<String, String> CAMPO_POR_COMPONENTE = Map.of(
            "Swap_In", "Swap_In_MB_s",
            "Swap_Out", "Swap_Out_MB_s",
            "Disco_Read_Bytes", "Disco_Read_MB_s",
            "Disco_Write_Bytes", "Disco_Write_MB_s",
            "Rede_Bytes_Enviados", "Rede_Bytes_Enviados_MB_s",
            "Rede_Bytes_Recebidos", "Rede_Bytes_Recebidos_MB_s");

    private final long ate;
    private final int leituras;
    private final boolean parcial;
    private final Map<String, Double> valores;
    private final Set<String> imputados;

    private LeituraAlerta(long ate, int leituras, boolean parcial,
                          Map<String, Double> valores, Set<String> imputados) {
        this.ate = ate;
        this.leituras = leituras;
        this.parcial = parcial;
        this.valores = valores;
        this.imputados = imputados;
    }

    public static LeituraAlerta de(ObjectMapper mapper, String conteudo) throws JsonProcessingException {
        JsonNode json = mapper.readTree(conteudo);
        if (json == null) {
            throw new IllegalArgumentException("java-alertas vazio.");
        }

        JsonNode ate = json.path("ate");
        if (!ate.isNumber()) {
            throw new IllegalArgumentException("java-alertas sem o campo 'ate'.");
        }

        JsonNode jsonValores = json.path("valores");
        if (!jsonValores.isObject()) {
            throw new IllegalArgumentException("java-alertas sem o objeto 'valores'.");
        }

        Map<String, Double> valores = new HashMap<>();
        Iterator<String> nomes = jsonValores.fieldNames();
        while (nomes.hasNext()) {
            String nome = nomes.next();
            JsonNode v = jsonValores.get(nome);
            valores.put(nome, (v == null || !v.isNumber()) ? null : v.asDouble());
        }

        Set<String> imputados = new HashSet<>();
        for (JsonNode n : json.path("imputados")) {
            imputados.add(n.asText());
        }

        return new LeituraAlerta(
                ate.asLong(),
                json.path("leituras").asInt(0),
                json.path("parcial").asBoolean(false),
                valores,
                imputados);
    }

    /** Nome do campo do java-alertas que corresponde ao nomeCodigo de um componente do banco. */
    public static String campoDoComponente(String nomeCodigo) {
        return CAMPO_POR_COMPONENTE.getOrDefault(nomeCodigo, nomeCodigo);
    }

    /** O campo existe no arquivo (mesmo que o valor seja null)? */
    public boolean temCampo(String campo) {
        return valores.containsKey(campo);
    }

    /** Valor do campo, ou null se não houver medição. */
    public Double valor(String campo) {
        return valores.get(campo);
    }

    public boolean foiImputado(String campo) {
        return imputados.contains(campo);
    }

    /** Horário do registro, em epoch ms. */
    public long getAte() { return ate; }

    public int getLeituras() { return leituras; }

    public boolean isParcial() { return parcial; }
}
