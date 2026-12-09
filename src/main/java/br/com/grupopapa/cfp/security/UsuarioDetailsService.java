package br.com.grupopapa.cfp.security;

import br.com.grupopapa.cfp.domain.Usuario;
import br.com.grupopapa.cfp.repository.UsuarioRepository;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class UsuarioDetailsService implements UserDetailsService {

    private final UsuarioRepository usuarioRepository;

    public UsuarioDetailsService(UsuarioRepository usuarioRepository) {
        this.usuarioRepository = usuarioRepository;
    }

    @Override
    @Transactional(readOnly = true)
    public UserDetails loadUserByUsername(String email) throws UsernameNotFoundException {
        return carregar(email, null);
    }

    /** Carrega o usuario ja com o CNPJ escolhido no portal (se for um dos vinculados a ele). */
    @Transactional(readOnly = true)
    public UsuarioAutenticado carregar(String email, Long fornecedorIdEscolhido) {
        Usuario usuario = usuarioRepository.findByEmailIgnoreCase(email)
                .orElseThrow(() -> new UsernameNotFoundException("Usuario ou senha invalidos"));
        // forca a carga dos fornecedores dentro da transacao
        if (usuario.getFornecedor() != null) {
            usuario.getFornecedor().getRazaoSocial();
        }
        usuario.getFornecedoresAdicionais().forEach(f -> f.getRazaoSocial());
        return new UsuarioAutenticado(usuario, fornecedorIdEscolhido);
    }
}
