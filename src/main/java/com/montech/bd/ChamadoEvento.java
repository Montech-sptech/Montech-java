package com.montech.bd;

import java.time.LocalDateTime;

/**
 * Tudo o que o evento de um chamado (ABERTO ou FECHADO) enviado ao bronze precisa carregar.
 * É montado pelo MontechDao a partir do join chamado + servidorcomponente + componente
 * + servidor + aeroporto, para que cada arquivo seja completo sozinho.
 */
public class ChamadoEvento {

    // chamado
    private Integer idChamado;
    private String titulo;
    private String descricao;
    private String tipoChamado;     // ATENCAO | CRITICO
    private String statusChamado;   // ABERTO | FECHADO (situação atual no banco)
    private String linkJira;
    private Double valorMedido;     // null nos chamados criados antes da coluna existir
    private LocalDateTime dtInicio;
    private LocalDateTime dtFim;    // null enquanto estiver aberto

    // componente monitorado
    private Integer idServidorComponente;
    private String nomeComponente;
    private String nomeCodigo;
    private String unidadeMedida;
    private Double limiteAtencao;
    private Double limiteCritico;

    // servidor
    private Integer idServidor;
    private String token;
    private String nomeServidor;

    // aeroporto e empresa
    private Integer idAeroporto;
    private String nomeAeroporto;
    private String codigoAeroporto;
    private Integer idEmpresa;

    public String getChaveJira() {
        if (linkJira == null) return null;
        return linkJira.substring(linkJira.lastIndexOf('/') + 1);
    }

    public Integer getIdChamado() { return idChamado; }
    public void setIdChamado(Integer idChamado) { this.idChamado = idChamado; }

    public String getTitulo() { return titulo; }
    public void setTitulo(String titulo) { this.titulo = titulo; }

    public String getDescricao() { return descricao; }
    public void setDescricao(String descricao) { this.descricao = descricao; }

    public String getTipoChamado() { return tipoChamado; }
    public void setTipoChamado(String tipoChamado) { this.tipoChamado = tipoChamado; }

    public String getStatusChamado() { return statusChamado; }
    public void setStatusChamado(String statusChamado) { this.statusChamado = statusChamado; }

    public String getLinkJira() { return linkJira; }
    public void setLinkJira(String linkJira) { this.linkJira = linkJira; }

    public Double getValorMedido() { return valorMedido; }
    public void setValorMedido(Double valorMedido) { this.valorMedido = valorMedido; }

    public LocalDateTime getDtInicio() { return dtInicio; }
    public void setDtInicio(LocalDateTime dtInicio) { this.dtInicio = dtInicio; }

    public LocalDateTime getDtFim() { return dtFim; }
    public void setDtFim(LocalDateTime dtFim) { this.dtFim = dtFim; }

    public Integer getIdServidorComponente() { return idServidorComponente; }
    public void setIdServidorComponente(Integer idServidorComponente) { this.idServidorComponente = idServidorComponente; }

    public String getNomeComponente() { return nomeComponente; }
    public void setNomeComponente(String nomeComponente) { this.nomeComponente = nomeComponente; }

    public String getNomeCodigo() { return nomeCodigo; }
    public void setNomeCodigo(String nomeCodigo) { this.nomeCodigo = nomeCodigo; }

    public String getUnidadeMedida() { return unidadeMedida; }
    public void setUnidadeMedida(String unidadeMedida) { this.unidadeMedida = unidadeMedida; }

    public Double getLimiteAtencao() { return limiteAtencao; }
    public void setLimiteAtencao(Double limiteAtencao) { this.limiteAtencao = limiteAtencao; }

    public Double getLimiteCritico() { return limiteCritico; }
    public void setLimiteCritico(Double limiteCritico) { this.limiteCritico = limiteCritico; }

    public Integer getIdServidor() { return idServidor; }
    public void setIdServidor(Integer idServidor) { this.idServidor = idServidor; }

    public String getToken() { return token; }
    public void setToken(String token) { this.token = token; }

    public String getNomeServidor() { return nomeServidor; }
    public void setNomeServidor(String nomeServidor) { this.nomeServidor = nomeServidor; }

    public Integer getIdAeroporto() { return idAeroporto; }
    public void setIdAeroporto(Integer idAeroporto) { this.idAeroporto = idAeroporto; }

    public String getNomeAeroporto() { return nomeAeroporto; }
    public void setNomeAeroporto(String nomeAeroporto) { this.nomeAeroporto = nomeAeroporto; }

    public String getCodigoAeroporto() { return codigoAeroporto; }
    public void setCodigoAeroporto(String codigoAeroporto) { this.codigoAeroporto = codigoAeroporto; }

    public Integer getIdEmpresa() { return idEmpresa; }
    public void setIdEmpresa(Integer idEmpresa) { this.idEmpresa = idEmpresa; }
}
