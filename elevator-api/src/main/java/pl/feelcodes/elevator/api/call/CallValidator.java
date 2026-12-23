package pl.feelcodes.elevator.api.call;

import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;
import pl.feelcodes.elevator.api.config.ElevatorLimits;
import pl.feelcodes.elevator.common.dto.Ids;

import java.util.regex.Pattern;

public class CallValidator implements ConstraintValidator<ValidCall, CallRequestDto> {

    private static final Pattern READABLE_IN_URL = Pattern.compile("[^/\\\\%;]*");

    private final ElevatorLimits limits;

    public CallValidator(ElevatorLimits limits) {
        this.limits = limits;
    }

    @Override
    public boolean isValid(CallRequestDto dto, ConstraintValidatorContext ctx) {
        if (dto == null) {
            return true;
        }
        boolean valid = true;
        ctx.disableDefaultConstraintViolation();

        Integer floor = dto.floor();
        if (floor == null || floor < 0 || floor > limits.getMaxFloor()) {
            ctx.buildConstraintViolationWithTemplate("must be between 0 and " + limits.getMaxFloor())
                    .addPropertyNode("floor")
                    .addConstraintViolation();
            valid = false;
        }

        String name = dto.elevatorName();
        if (name == null || !limits.getElevators().contains(name)) {
            ctx.buildConstraintViolationWithTemplate("must be one of " + limits.getElevators())
                    .addPropertyNode("elevatorName")
                    .addConstraintViolation();
            valid = false;
        }

        if (dto.id() != null && !(Ids.valid(dto.id()) && READABLE_IN_URL.matcher(dto.id()).matches())) {
            ctx.buildConstraintViolationWithTemplate(Ids.Rule() + ", and without / % ; or backslash")
                    .addPropertyNode("id")
                    .addConstraintViolation();
            valid = false;
        }
        return valid;
    }
}
