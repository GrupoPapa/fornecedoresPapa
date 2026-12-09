package br.com.grupopapa.cfp.security;

import br.com.grupopapa.cfp.domain.Fornecedor;
import br.com.grupopapa.cfp.domain.Usuario;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.UserDetails;

import java.util.Collection;
import java.util.List;

public class UsuarioAutenticado implements UserDetails {

    private final Usuario usuario;
    /** CNPJ em uso nesta requisicao: o principal ou um dos adicionais escolhido no seletor. */
    private final Fornecedor fornecedorAtivo;

    public UsuarioAutenticado(Usuario usuario) {
        this(usuario, null);
    }

    /**
     * @param fornecedorIdEscolhido CNPJ escolhido no portal (cabecalho X-Fornecedor-Id). So e aceito se
     *                              estiver vinculado ao usuario; senao vale o fornecedor principal.
     */
    public UsuarioAutenticado(Usuario usuario, Long fornecedorIdEscolhido) {
        this.usuario = usuario;
        Fornecedor ativo = usuario.getFornecedor();
        if (ativo != null && !Boolean.TRUE.equals(ativo.getAtivo())) {
            // principal inativo: comeca pelo primeiro CNPJ vinculado que esteja ativo
            ativo = usuario.fornecedoresPermitidos().stream()
                    .filter(f -> Boolean.TRUE.equals(f.getAtivo())).findFirst().orElse(ativo);
        }
        if (fornecedorIdEscolhido != null && !usuario.isAdmin()) {
            for (Fornecedor f : usuario.fornecedoresPermitidos()) {
                if (fornecedorIdEscolhido.equals(f.getId()) && Boolean.TRUE.equals(f.getAtivo())) {
                    ativo = f;
                    break;
                }
            }
        }
        this.fornecedorAtivo = ativo;
    }

    public Usuario getUsuario() { return usuario; }

    public Long getId() { return usuario.getId(); }

    /** Fornecedor (CNPJ) em uso agora. Use este, e nao usuario.getFornecedor(). */
    public Fornecedor getFornecedor() { return fornecedorAtivo; }

    public Long getFornecedorId() {
        return fornecedorAtivo != null ? fornecedorAtivo.getId() : null;
    }

    public boolean isAdmin() { return usuario.isAdmin(); }

    @Override
    public Collection<? extends GrantedAuthority> getAuthorities() {
        return List.of(new SimpleGrantedAuthority("ROLE_" + usuario.getPerfil().name()));
    }

    @Override public String getPassword() { return usuario.getSenha(); }
    @Override public String getUsername() { return usuario.getEmail(); }
    @Override public boolean isAccountNonExpired() { return true; }
    @Override public boolean isAccountNonLocked() { return true; }
    @Override public boolean isCredentialsNonExpired() { return true; }
    @Override public boolean isEnabled() { return Boolean.TRUE.equals(usuario.getAtivo()); }
}
