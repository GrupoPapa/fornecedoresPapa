package br.com.grupopapa.cfp.dto;

import br.com.grupopapa.cfp.domain.Fornecedor;
import br.com.grupopapa.cfp.domain.Perfil;
import br.com.grupopapa.cfp.domain.TipoFornecedor;
import br.com.grupopapa.cfp.domain.Usuario;

import java.time.OffsetDateTime;
import java.util.List;

public record UsuarioResponse(
        Long id, String nome, String email, Perfil perfil,
        Long fornecedorId, String fornecedorNome, TipoFornecedor fornecedorTipo,
        Boolean ativo, Boolean trocarSenha, OffsetDateTime ultimoAcesso,
        Boolean farHabilitado, Long fornecedorCodErp, String fornecedorCnpj, Boolean aprovaDiretoria,
        /** fornecedor principal do cadastro (o fornecedorId acima e o CNPJ em uso) */
        Long fornecedorPrincipalId,
        /** todos os CNPJs que o usuario pode acessar: principal primeiro */
        List<FornecedorVinculado> fornecedores) {

    public record FornecedorVinculado(Long id, String razaoSocial, String cnpj, Long codErp, Boolean ativo) {
        static FornecedorVinculado de(Fornecedor f) {
            return new FornecedorVinculado(f.getId(), f.getRazaoSocial(), f.getCnpj(), f.getCodFornecedorErp(), f.getAtivo());
        }
    }

    /** Usuario com o fornecedor principal em uso (cadastro de usuarios, login). */
    public static UsuarioResponse de(Usuario u) {
        return de(u, u.getFornecedor());
    }

    /** Usuario com o CNPJ em uso informado (o escolhido no seletor do portal). */
    public static UsuarioResponse de(Usuario u, Fornecedor f) {
        return new UsuarioResponse(
                u.getId(), u.getNome(), u.getEmail(), u.getPerfil(),
                f != null ? f.getId() : null,
                f != null ? f.getRazaoSocial() : null,
                f != null ? f.getTipo() : null,
                u.getAtivo(), u.getTrocarSenha(), u.getDataUltimoAcesso(),
                u.isAdmin() || (f != null && f.isFarHabilitado()),
                f != null ? f.getCodFornecedorErp() : null,
                f != null ? f.getCnpj() : null,
                u.isAdmin() && u.isAprovaDiretoria(),
                u.getFornecedor() != null ? u.getFornecedor().getId() : null,
                u.fornecedoresPermitidos().stream().map(FornecedorVinculado::de).toList());
    }
}
