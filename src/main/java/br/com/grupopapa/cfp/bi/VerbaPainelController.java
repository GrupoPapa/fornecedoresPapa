package br.com.grupopapa.cfp.bi;

import br.com.grupopapa.cfp.security.UsuarioLogado;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.Map;

/** Painel de verbas (WinThor) do B.I.: fornecedor ve o grupo dele; admin ve todos ou um fornecedor. */
@RestController
@RequestMapping("/api/bi/verbas")
@Tag(name = "B.I. - verbas")
public class VerbaPainelController {

    private final VerbaPainelService service;

    public VerbaPainelController(VerbaPainelService service) {
        this.service = service;
    }

    @GetMapping
    @Operation(summary = "Verbas emitidas no periodo, com indicadores (somente leitura)")
    public Map<String, Object> painel(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate dataInicio,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate dataFim,
            @RequestParam(required = false) Long fornecedorId) {
        return service.painel(UsuarioLogado.obter(), dataInicio, dataFim, fornecedorId);
    }

    @GetMapping("/{numVerba}")
    @Operation(summary = "Detalhe da verba: aplicacoes, movimentos e (admin) auditoria")
    public Map<String, Object> detalhe(@PathVariable long numVerba) {
        return service.detalhe(UsuarioLogado.obter(), numVerba);
    }
}
