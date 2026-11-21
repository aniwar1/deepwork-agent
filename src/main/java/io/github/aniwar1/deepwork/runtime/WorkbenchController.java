package io.github.aniwar1.deepwork.runtime;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

@Controller
class WorkbenchController {
    @GetMapping("/")
    String workbench() {
        return "redirect:/workbench.html";
    }
}
