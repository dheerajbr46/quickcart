package com.quickcart.payment.api;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import com.quickcart.payment.application.WebhookService;

/** Not behind gateway auth: authenticity comes from the HMAC over the raw body, verified before parsing. */
@RestController
class WebhookController {

    private final WebhookService webhooks;

    WebhookController(WebhookService webhooks) {
        this.webhooks = webhooks;
    }

    @PostMapping("/webhooks/psp")
    ResponseEntity<Void> receive(@RequestBody byte[] body,
            @RequestHeader(value = "X-PSP-Signature", required = false) String signature) {
        if (!webhooks.signatureValid(body, signature)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        webhooks.handle(body);
        return ResponseEntity.ok().build();
    }
}
