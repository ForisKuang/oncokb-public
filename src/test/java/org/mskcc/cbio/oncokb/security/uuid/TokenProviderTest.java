package org.mskcc.cbio.oncokb.security.uuid;

import org.junit.jupiter.api.Test;
import org.mskcc.cbio.oncokb.domain.Token;
import org.mskcc.cbio.oncokb.domain.User;
import org.mskcc.cbio.oncokb.repository.UserRepository;
import org.mskcc.cbio.oncokb.service.TokenService;
import org.springframework.security.core.Authentication;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class TokenProviderTest {

    @Test
    void authenticationCarriesUserIdWithoutAnotherLookup() {
        UserRepository userRepository = mock(UserRepository.class);
        TokenService tokenService = mock(TokenService.class);
        User user = new User();
        user.setId(42L);
        user.setLogin("alice@example.org");
        UUID uuid = UUID.randomUUID();
        when(tokenService.findByToken(uuid)).thenReturn(Optional.of(new Token().token(uuid).user(user)));
        when(userRepository.findOneWithAuthoritiesByLogin("alice@example.org")).thenReturn(Optional.of(user));

        Authentication authentication = new TokenProvider(userRepository, tokenService).getAuthentication(uuid);

        assertThat(authentication.getDetails()).isEqualTo(42L);
        assertThat(authentication.getPrincipal()).isEqualTo("alice@example.org");
        assertThat(authentication.getCredentials()).isEqualTo(uuid);
        verify(tokenService).findByToken(uuid);
        verify(userRepository).findOneWithAuthoritiesByLogin("alice@example.org");
        verifyNoMoreInteractions(tokenService, userRepository);
    }
}
