package cn.hollis.llm.mentor.agent.runtime;

import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

@Controller
@Profile("!full")
class WorkbenchController {
    @GetMapping("/")
    String workbench() {
        return "redirect:/workbench.html";
    }
}
