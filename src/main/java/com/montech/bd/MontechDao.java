package com.montech.bd;

import org.springframework.jdbc.core.BeanPropertyRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;

import java.math.BigDecimal;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.LocalDateTime;
import java.util.List;

public class MontechDao {
    private final JdbcTemplate jdbcTemplate;

    public MontechDao(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public void BuscarServidores() {
        List<Servidor> servidores = jdbcTemplate.query("SELECT * FROM servidor;", new BeanPropertyRowMapper<>(Servidor.class));
        for (Servidor servidor : servidores) {
            System.out.println(servidor.getNomeServidor());
        }
    }

    public Servidor BuscarServidor(String token) {
        String sql = "SELECT idServidor, token, nomeServidor, sistemaOperacional, intervaloColeta, statusAtividade, fkAeroporto FROM servidor WHERE token = ?";

        return jdbcTemplate.queryForObject(sql, new BeanPropertyRowMapper<>(Servidor.class), token);
    }

    public Aeroporto buscarAeroportoId(Integer id) {
        String sql = "SELECT idAeroporto, nome, codigoAeroporto, statusAtividade, urlJira, tokenJira, emailJira FROM aeroporto WHERE idAeroporto = ?;";

        return jdbcTemplate.queryForObject(sql, new BeanPropertyRowMapper<>(Aeroporto.class), id);
    }

    public List<ServidorMonitorado> listarServidoresAtivos() {
        String sql = "SELECT s.idServidor, s.token, s.nomeServidor, s.fkAeroporto, a.fkEmpresa "
                + "FROM servidor s "
                + "JOIN aeroporto a ON a.idAeroporto = s.fkAeroporto "
                + "WHERE s.statusAtividade = 1 AND a.statusAtividade = 1";

        return jdbcTemplate.query(sql, (rs, i) -> new ServidorMonitorado(
                rs.getInt("idServidor"),
                rs.getString("token"),
                rs.getString("nomeServidor"),
                rs.getInt("fkAeroporto"),
                rs.getInt("fkEmpresa")));
    }

    public List<LimiteComponente> listarLimites(Integer idServidor) {
        String sql = "SELECT sc.idServidorComponente, c.nomeComponente, c.nomeCodigo, c.unidadeMedida, "
                + "sc.limiteAtencao, sc.limiteCritico "
                + "FROM servidorcomponente sc "
                + "JOIN componente c ON c.idComponente = sc.fkComponente "
                + "WHERE sc.fkServidor = ?";

        return jdbcTemplate.query(sql, (rs, i) -> {
            java.math.BigDecimal atencao = rs.getBigDecimal("limiteAtencao");
            java.math.BigDecimal critico = rs.getBigDecimal("limiteCritico");
            return new LimiteComponente(
                    rs.getInt("idServidorComponente"),
                    rs.getString("nomeComponente"),
                    rs.getString("nomeCodigo"),
                    rs.getString("unidadeMedida"),
                    atencao == null ? null : atencao.doubleValue(),
                    critico == null ? null : critico.doubleValue());
        }, idServidor);
    }

    // ---------------------------------------------------------------
    // CHAMADO
    // ---------------------------------------------------------------

    public int inserirChamado(String titulo, String descricao, String tipoChamado,
                              String linkJira, LocalDateTime dtInicio, Integer fkServidorComponente,
                              Double valorMedido) {
        String sql = "INSERT INTO chamado (titulo, descricao, tipoChamado, linkJira, dt_inicio, "
                + "fkServidorComponente, valorMedido) VALUES (?, ?, ?, ?, ?, ?, ?)";

        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(con -> {
            PreparedStatement ps = con.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, titulo);
            ps.setString(2, descricao);
            ps.setString(3, tipoChamado);
            ps.setString(4, linkJira);
            ps.setObject(5, dtInicio);
            ps.setInt(6, fkServidorComponente);
            if (valorMedido == null) {
                ps.setNull(7, Types.DECIMAL);
            } else {
                ps.setDouble(7, valorMedido);
            }
            return ps;
        }, keyHolder);

        Number id = keyHolder.getKey();
        if (id == null) {
            throw new IllegalStateException("O banco não devolveu o idChamado do chamado recém-inserido.");
        }
        return id.intValue();
    }

    public ChamadoAberto buscarChamadoAbertoPorComponente(Integer fkServidorComponente) {
        String sql = """
        SELECT c.idChamado, c.titulo, c.linkJira, c.tipoChamado,
               c.fkServidorComponente, s.fkAeroporto
        FROM chamado c
        JOIN servidorcomponente sc ON sc.idServidorComponente = c.fkServidorComponente
        JOIN servidor s ON s.idServidor = sc.fkServidor
        WHERE c.fkServidorComponente = ?
          AND c.statusChamado = 'ABERTO'
          AND c.dt_fim IS NULL
        ORDER BY c.dt_inicio DESC
        LIMIT 1
        """;
        List<ChamadoAberto> encontrados = jdbcTemplate.query(sql, (rs, i) -> new ChamadoAberto(
                rs.getInt("idChamado"), rs.getString("titulo"), rs.getString("linkJira"),
                rs.getInt("fkServidorComponente"), rs.getInt("fkAeroporto"),
                rs.getString("tipoChamado")), fkServidorComponente);
        return encontrados.isEmpty() ? null : encontrados.get(0);
    }

    /** Atualiza criticidade, medição e marca que evoluiu de ATENCAO para CRITICO. */
    public void atualizarChamadoAberto(Integer idChamado, String titulo, String descricao,
                                       String tipoChamado, Double valorMedido) {
        String sql = "UPDATE chamado SET titulo = ?, descricao = ?, tipoChamado = ?, "
                + "evoluiu_critico = 1, valorMedido = ? "
                + "WHERE idChamado = ? AND statusChamado = 'ABERTO' AND dt_fim IS NULL";
        jdbcTemplate.update(sql, titulo, descricao, tipoChamado, valorMedido, idChamado);
        // O evento ABERTO do bronze será reenviado como PROGRESSIVO.
        jdbcTemplate.update("UPDATE chamado SET dt_envio_bronze_aberto = NULL WHERE idChamado = ?", idChamado);
    }

    public boolean existeChamadoAberto(Integer fkServidorComponente, String tipoChamado) {
        String sql = "SELECT COUNT(*) FROM chamado "
                + "WHERE fkServidorComponente = ? AND tipoChamado = ? "
                + "AND statusChamado = 'ABERTO' AND dt_fim IS NULL";

        Integer qtd = jdbcTemplate.queryForObject(sql, Integer.class, fkServidorComponente, tipoChamado);
        return qtd > 0;
    }

    public List<ChamadoAberto> listarChamadosAbertos() {
        String sql = """
        SELECT c.idChamado, c.titulo, c.linkJira,
               c.fkServidorComponente, s.fkAeroporto
        FROM chamado c
        JOIN servidorcomponente sc ON sc.idServidorComponente = c.fkServidorComponente
        JOIN servidor s ON s.idServidor = sc.fkServidor
        WHERE c.statusChamado = 'ABERTO'
        """;
        return jdbcTemplate.query(sql, (rs, i) -> new ChamadoAberto(
                rs.getInt("idChamado"),
                rs.getString("titulo"),
                rs.getString("linkJira"),
                rs.getInt("fkServidorComponente"),
                rs.getInt("fkAeroporto")));
    }

    public void fecharChamado(Integer idChamado, LocalDateTime dtFim) {
        String sql = "UPDATE chamado SET statusChamado = 'FECHADO', dt_fim = GREATEST(?, dt_inicio) "
                + "WHERE idChamado = ?";

        jdbcTemplate.update(sql, dtFim, idChamado);
    }

    // ---------------------------------------------------------------
    // CHAMADO: eventos para o bronze e notificação (controle de envio)
    // ---------------------------------------------------------------

    private static final String SELECT_EVENTO = """
        SELECT c.idChamado, c.titulo, c.descricao,
               CASE WHEN c.evoluiu_critico = 1 THEN 'PROGRESSIVO' ELSE c.tipoChamado END AS tipoChamado,
               c.statusChamado, c.linkJira,
               c.valorMedido, c.dt_inicio, c.dt_fim,
               sc.idServidorComponente, sc.limiteAtencao, sc.limiteCritico,
               comp.nomeComponente, comp.nomeCodigo, comp.unidadeMedida,
               s.idServidor, s.token, s.nomeServidor,
               a.idAeroporto, a.nome AS nomeAeroporto, a.codigoAeroporto, a.fkEmpresa AS idEmpresa
        FROM chamado c
        JOIN servidorcomponente sc ON sc.idServidorComponente = c.fkServidorComponente
        JOIN componente comp ON comp.idComponente = sc.fkComponente
        JOIN servidor s ON s.idServidor = sc.fkServidor
        JOIN aeroporto a ON a.idAeroporto = s.fkAeroporto
        """;

    public ChamadoEvento buscarChamadoEvento(Integer idChamado) {
        List<ChamadoEvento> lista = jdbcTemplate.query(
                SELECT_EVENTO + " WHERE c.idChamado = ?",
                (rs, i) -> mapearEvento(rs),
                idChamado);
        return lista.isEmpty() ? null : lista.get(0);
    }

    public List<ChamadoEvento> listarPendentesBronzeAberto(int limite) {
        String sql = SELECT_EVENTO
                + " WHERE c.dt_envio_bronze_aberto IS NULL ORDER BY c.idChamado LIMIT ?";
        return jdbcTemplate.query(sql, (rs, i) -> mapearEvento(rs), limite);
    }

    public List<ChamadoEvento> listarPendentesBronzeFechado(int limite) {
        String sql = SELECT_EVENTO
                + " WHERE c.statusChamado = 'FECHADO' AND c.dt_fim IS NOT NULL"
                + " AND c.dt_envio_bronze_aberto IS NOT NULL"
                + " AND c.dt_envio_bronze_fechado IS NULL"
                + " ORDER BY c.idChamado LIMIT ?";
        return jdbcTemplate.query(sql, (rs, i) -> mapearEvento(rs), limite);
    }

    public List listarPendentesNotificacao(int limite) {
        String sql = SELECT_EVENTO
                + " WHERE c.dt_notificacao_sns IS NULL AND c.statusChamado = 'ABERTO'"
                + " ORDER BY c.idChamado LIMIT ?";
        return jdbcTemplate.query(sql, (rs, i) -> mapearEvento(rs), limite);
    }
    public void marcarEnviadoBronzeAberto(Integer idChamado, LocalDateTime quando) {
        jdbcTemplate.update("UPDATE chamado SET dt_envio_bronze_aberto = ? WHERE idChamado = ?",
                quando, idChamado);
    }
    public void marcarEnviadoBronzeFechado(Integer idChamado, LocalDateTime quando) {
        jdbcTemplate.update("UPDATE chamado SET dt_envio_bronze_fechado = ? WHERE idChamado = ?",
                quando, idChamado);
    }
    public void marcarNotificadoSns(Integer idChamado, LocalDateTime quando) {
        jdbcTemplate.update("UPDATE chamado SET dt_notificacao_sns = ? WHERE idChamado = ?",
                quando, idChamado);
    }
    private ChamadoEvento mapearEvento(ResultSet rs) throws SQLException {
        ChamadoEvento e = new ChamadoEvento();
        e.setIdChamado(rs.getInt("idChamado"));
        e.setTitulo(rs.getString("titulo"));
        e.setDescricao(rs.getString("descricao"));
        e.setTipoChamado(rs.getString("tipoChamado"));
        e.setStatusChamado(rs.getString("statusChamado"));
        e.setLinkJira(rs.getString("linkJira"));
        e.setValorMedido(paraDouble(rs.getBigDecimal("valorMedido")));
        e.setDtInicio(rs.getObject("dt_inicio", LocalDateTime.class));
        e.setDtFim(rs.getObject("dt_fim", LocalDateTime.class));
        e.setIdServidorComponente(rs.getInt("idServidorComponente"));
        e.setLimiteAtencao(paraDouble(rs.getBigDecimal("limiteAtencao")));
        e.setLimiteCritico(paraDouble(rs.getBigDecimal("limiteCritico")));
        e.setNomeComponente(rs.getString("nomeComponente"));
        e.setNomeCodigo(rs.getString("nomeCodigo"));
        e.setUnidadeMedida(rs.getString("unidadeMedida"));
        e.setIdServidor(rs.getInt("idServidor"));
        e.setToken(rs.getString("token"));
        e.setNomeServidor(rs.getString("nomeServidor"));
        e.setIdAeroporto(rs.getInt("idAeroporto"));
        e.setNomeAeroporto(rs.getString("nomeAeroporto"));
        e.setCodigoAeroporto(rs.getString("codigoAeroporto"));
        e.setIdEmpresa(rs.getInt("idEmpresa"));
        return e;
    }
    private static Double paraDouble(BigDecimal valor) {
        return valor == null ? null : valor.doubleValue();
    }
}