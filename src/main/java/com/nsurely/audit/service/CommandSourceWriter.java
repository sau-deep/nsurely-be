package com.nsurely.audit.service;

import com.nsurely.audit.domain.CommandSource;
import com.nsurely.audit.repository.CommandSourceRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class CommandSourceWriter {

    private final CommandSourceRepository commands;

    public CommandSourceWriter(CommandSourceRepository commands) {
        this.commands = commands;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public CommandSource saveNew(CommandSource command) {
        return commands.saveAndFlush(command);
    }

    @Transactional(propagation = Propagation.REQUIRED)
    public CommandSource saveSame(CommandSource command) {
        return commands.saveAndFlush(command);
    }
}
