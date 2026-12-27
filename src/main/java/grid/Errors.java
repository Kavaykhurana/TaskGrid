package grid;

import org.springframework.web.bind.annotation.*;
import org.springframework.http.HttpStatus;
import org.springframework.dao.*;
import java.util.Map;

@RestControllerAdvice
class Errors {
    @ExceptionHandler(IllegalArgumentException.class) @ResponseStatus(HttpStatus.BAD_REQUEST)
    Map<String,String> invalid(IllegalArgumentException e){return Map.of("message","Check the workflow, inputs and workspace limits.");}
    @ExceptionHandler(EmptyResultDataAccessException.class) @ResponseStatus(HttpStatus.NOT_FOUND)
    void missing(){}
    @ExceptionHandler({DataIntegrityViolationException.class,OptimisticLockingFailureException.class}) @ResponseStatus(HttpStatus.CONFLICT)
    void conflict(){}
}
