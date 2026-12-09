package br.com.grupopapa.cfp.domain;

import jakarta.persistence.*;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

@Entity
@Table(name = "CFP_USUARIO")
public class Usuario {

    @Id
    @GeneratedValue(strategy = GenerationType.SEQUENCE, generator = "seqUsuario")
    @SequenceGenerator(name = "seqUsuario", sequenceName = "SEQ_CFP_USUARIO", allocationSize = 1)
    @Column(name = "ID")
    private Long id;

    @ManyToOne(fetch = FetchType.EAGER)
    @JoinColumn(name = "FORNECEDOR_ID")
    private Fornecedor fornecedor;

    /** Outros CNPJs que o usuario pode acessar, alem do principal (script 22). */
    @ManyToMany(fetch = FetchType.EAGER)
    @JoinTable(name = "CFP_USUARIO_FORNECEDOR",
            joinColumns = @JoinColumn(name = "USUARIO_ID"),
            inverseJoinColumns = @JoinColumn(name = "FORNECEDOR_ID"))
    private Set<Fornecedor> fornecedoresAdicionais = new LinkedHashSet<>();

    @Column(name = "NOME", nullable = false, length = 150)
    private String nome;

    @Column(name = "EMAIL", nullable = false, length = 150, unique = true)
    private String email;

    @Column(name = "SENHA", nullable = false, length = 100)
    private String senha;

    @Enumerated(EnumType.STRING)
    @Column(name = "PERFIL", nullable = false, length = 20)
    private Perfil perfil;

    @Column(name = "ATIVO", nullable = false)
    private Boolean ativo = Boolean.TRUE;

    /** Diretoria: aprova os pedidos de compra que os analistas enviam (script 21). */
    @Column(name = "APROVA_DIRETORIA", nullable = false)
    private Boolean aprovaDiretoria = Boolean.FALSE;

    @Column(name = "TROCAR_SENHA", nullable = false)
    private Boolean trocarSenha = Boolean.TRUE;

    @Column(name = "DT_ULTIMO_ACESSO")
    private OffsetDateTime dataUltimoAcesso;

    @Column(name = "DT_CRIACAO", nullable = false, updatable = false)
    private OffsetDateTime dataCriacao;

    @Column(name = "DT_ATUALIZACAO")
    private OffsetDateTime dataAtualizacao;

    @PrePersist
    void aoCriar() {
        this.dataCriacao = OffsetDateTime.now();
    }

    @PreUpdate
    void aoAtualizar() {
        this.dataAtualizacao = OffsetDateTime.now();
    }

    public boolean isAdmin() { return Perfil.ADMIN.equals(perfil); }

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Fornecedor getFornecedor() { return fornecedor; }
    public void setFornecedor(Fornecedor fornecedor) { this.fornecedor = fornecedor; }
    public Set<Fornecedor> getFornecedoresAdicionais() { return fornecedoresAdicionais; }
    public void setFornecedoresAdicionais(Set<Fornecedor> f) { this.fornecedoresAdicionais = f; }

    /** Principal primeiro e depois os adicionais (por razao social), sem repetir. */
    public List<Fornecedor> fornecedoresPermitidos() {
        List<Fornecedor> r = new ArrayList<>();
        if (fornecedor != null) r.add(fornecedor);
        if (fornecedoresAdicionais != null) {
            fornecedoresAdicionais.stream()
                    .filter(f -> fornecedor == null || !Objects.equals(f.getId(), fornecedor.getId()))
                    .sorted(Comparator.comparing(f -> f.getRazaoSocial() == null ? "" : f.getRazaoSocial()))
                    .forEach(r::add);
        }
        return r;
    }

    public String getNome() { return nome; }
    public void setNome(String nome) { this.nome = nome; }
    public String getEmail() { return email; }
    public void setEmail(String email) { this.email = email; }
    public String getSenha() { return senha; }
    public void setSenha(String senha) { this.senha = senha; }
    public Perfil getPerfil() { return perfil; }
    public void setPerfil(Perfil perfil) { this.perfil = perfil; }
    public Boolean getAtivo() { return ativo; }
    public void setAtivo(Boolean ativo) { this.ativo = ativo; }
    public boolean isAprovaDiretoria() { return Boolean.TRUE.equals(aprovaDiretoria); }
    public void setAprovaDiretoria(Boolean aprovaDiretoria) { this.aprovaDiretoria = Boolean.TRUE.equals(aprovaDiretoria); }
    public Boolean getTrocarSenha() { return trocarSenha; }
    public void setTrocarSenha(Boolean trocarSenha) { this.trocarSenha = trocarSenha; }
    public OffsetDateTime getDataUltimoAcesso() { return dataUltimoAcesso; }
    public void setDataUltimoAcesso(OffsetDateTime dataUltimoAcesso) { this.dataUltimoAcesso = dataUltimoAcesso; }
    public OffsetDateTime getDataCriacao() { return dataCriacao; }
}
