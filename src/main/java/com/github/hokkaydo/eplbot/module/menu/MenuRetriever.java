package com.github.hokkaydo.eplbot.module.menu;

import java.util.Optional;

public interface MenuRetriever {

    // Retrieves the menu image currently displayed on the website, if available
    Optional<byte[]> retrieveMenu();

}
