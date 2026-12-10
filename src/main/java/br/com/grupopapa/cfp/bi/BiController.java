package br.com.grupopapa.cfp.bi;

import br.com.grupopapa.cfp.security.UsuarioLogado;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** Indicadores (B.I.): fornecedor ve os dele; admin ve todos ou filtra por fornecedor. */
@RestController
@RequestMapping("/api/bi")
@Tag(name = "B.I. - indicadores")
public class BiController {

    private final BiService service;

    public BiController(BiService service) {
        this.service = service;
    }

    @GetMapping
    @Operation(summary = "Indicadores do periodo (dias) - fornecedor: so os dele; admin: todos ou fornecedorId")
    public Map<String, Object> indicadores(@RequestParam(defaultValue = "90") int dias,
                                           @RequestParam(required = false) Long fornecedorId) {
        int d = Math.max(7, Math.min(dias, 730));
        return service.indicadores(UsuarioLogado.obter(), d, fornecedorId);
    }
}
